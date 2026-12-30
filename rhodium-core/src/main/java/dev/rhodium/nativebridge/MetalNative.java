package dev.rhodium.nativebridge;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BOOLEAN;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Java 25 Foreign Function & Memory (FFM) bindings to {@code librhodium_metal.dylib}.
 * Zero JNI boilerplate; every native handle is passed as an opaque {@code long} pointer.
 */
public final class MetalNative {
    private static final String RESOURCE_PATH = "/natives/macos-arm64/librhodium_metal.dylib";
    private static final Linker LINKER = Linker.nativeLinker();

    private static volatile boolean loaded;
    private static SymbolLookup lookup;

    // Context & lifecycle
    private static MethodHandle ctxCreate;
    private static MethodHandle ctxCreateWithMode;
    private static MethodHandle ctxDestroy;
    private static MethodHandle ctxDeviceName;
    private static MethodHandle ctxLimits;
    private static MethodHandle ctxResidencyCount;
    private static MethodHandle ctxCompletedSubmit;
    private static MethodHandle ctxLastGpuTimeNs;
    private static MethodHandle ctxWaitSubmit;
    private static MethodHandle poolPush;
    private static MethodHandle poolPop;
    private static MethodHandle release;
    private static MethodHandle setLabel;

    // Buffers
    private static MethodHandle bufferCreate;
    private static MethodHandle bufferContents;
    private static MethodHandle bufferGpuAddress;

    // Textures & samplers
    private static MethodHandle textureCreate;
    private static MethodHandle textureView;
    private static MethodHandle textureBufferView;
    private static MethodHandle textureBufferAlignment;
    private static MethodHandle samplerCreate;

    // Shaders, binary archives & pipelines
    private static MethodHandle binaryArchiveOpen;
    private static MethodHandle binaryArchiveSave;
    private static MethodHandle libraryCreate;
    private static MethodHandle pipelineCreate;
    private static MethodHandle computePipelineCreate;
    private static MethodHandle depthStateCreate;

    // Frame, blits, clears
    private static MethodHandle frameBegin;
    private static MethodHandle frameCommit;
    private static MethodHandle frameWaitCompleted;
    private static MethodHandle blitCopyBuffer;
    private static MethodHandle blitFillBuffer;
    private static MethodHandle clearStorageTexture;
    private static MethodHandle blitBufferToTexture;
    private static MethodHandle blitTextureToBuffer;
    private static MethodHandle blitTextureToTexture;
    private static MethodHandle blitGenerateMipmaps;
    private static MethodHandle clearTexture;
    private static MethodHandle clearRegion;

    // Render pass
    private static MethodHandle passBegin;
    private static MethodHandle passBeginEx;
    private static MethodHandle passEnd;
    private static MethodHandle passPushDebug;
    private static MethodHandle passPopDebug;
    private static MethodHandle passSetPipeline;
    private static MethodHandle passSetViewport;
    private static MethodHandle passSetScissor;
    private static MethodHandle passSetVertexBuffer;
    private static MethodHandle passBindBuffer;
    private static MethodHandle passBindTexture;
    private static MethodHandle passBindSampler;
    private static MethodHandle passBindBatch;
    private static MethodHandle passSetBytes;
    private static MethodHandle passDraw;
    private static MethodHandle passDrawIndexed;
    private static MethodHandle passMultiDraw;
    private static MethodHandle passMultiDrawIndexed;
    private static MethodHandle passDrawIndirect;
    private static MethodHandle passDrawIndexedIndirect;

    /** Zero-allocation per-thread off-heap scratch segments for passBegin & passBindBatch. */
    private static final class PassScratch {
        final Arena arena = Arena.ofAuto();
        final MemorySegment colorTexs = arena.allocate(ADDRESS, 8);
        final MemorySegment colorMips = arena.allocate(JAVA_INT, 8);
        final MemorySegment colorLoads = arena.allocate(JAVA_INT, 8);
        final MemorySegment colorStores = arena.allocate(JAVA_INT, 8);
        final MemorySegment clearRgba = arena.allocate(JAVA_FLOAT, 32);

        final MemorySegment texStages = arena.allocate(JAVA_INT, 64);
        final MemorySegment texSlots = arena.allocate(JAVA_INT, 64);
        final MemorySegment texHandles = arena.allocate(ADDRESS, 64);
        final MemorySegment smpStages = arena.allocate(JAVA_INT, 16);
        final MemorySegment smpSlots = arena.allocate(JAVA_INT, 16);
        final MemorySegment smpHandles = arena.allocate(ADDRESS, 16);
    }

    private static final ThreadLocal<PassScratch> PASS_SCRATCH = ThreadLocal.withInitial(PassScratch::new);

    // Compute pass
    private static MethodHandle computeBegin;
    private static MethodHandle computeSetPipeline;
    private static MethodHandle computeBindBuffer;
    private static MethodHandle computeBindTexture;
    private static MethodHandle computeBindSampler;
    private static MethodHandle computeBindAccel;
    private static MethodHandle computeUseResource;
    private static MethodHandle computeSetBytes;
    private static MethodHandle computeDispatch;
    private static MethodHandle computeEnd;

    // Hardware Ray Tracing (BLAS / TLAS)
    private static MethodHandle accelBuildBlas;
    private static MethodHandle accelBuildTlas;

    // Surface & present
    private static MethodHandle layerSetup;
    private static MethodHandle layerConfigure;
    private static MethodHandle layerDisplayTiming;
    private static MethodHandle layerNextDrawable;
    private static MethodHandle layerPrefetchDrawable;
    private static MethodHandle presentBlit;

    // MetalFX
    private static MethodHandle mfxSpatialCreate;
    private static MethodHandle mfxSpatialEncode;
    private static MethodHandle mfxTemporalCreate;
    private static MethodHandle mfxTemporalEncode;
    private static MethodHandle mfxFrameGenCreate;
    private static MethodHandle mfxFrameGenEncode;
    private static MethodHandle mfxDenoisedCreate;
    private static MethodHandle mfxDenoisedEncode;

    private MetalNative() {}

    public static synchronized void load() throws IOException {
        if (loaded) {
            return;
        }
        Path libPath = resolveLibraryPath();
        lookup = SymbolLookup.libraryLookup(libPath, Arena.global());
        bindAll();
        loaded = true;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    private static Path resolveLibraryPath() throws IOException {
        String override = System.getProperty("rhodium.native.path");
        if (override == null || override.isBlank()) {
            override = System.getProperty("iridis.native.path");
        }
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override);
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath();
            }
        }
        try (InputStream in = MetalNative.class.getResourceAsStream(RESOURCE_PATH)) {
            if (in == null) {
                throw new IOException("Native Metal bridge not found at resource path " + RESOURCE_PATH);
            }
            Path dir = Files.createTempDirectory("rhodium-metal-native");
            Path out = dir.resolve("librhodium_metal.dylib");
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
            out.toFile().deleteOnExit();
            dir.toFile().deleteOnExit();
            return out;
        }
    }

    private static MethodHandle fn(String name, MemoryLayout ret, MemoryLayout... args) {
        MemorySegment sym = lookup.find(name)
            .orElseThrow(() -> new UnsatisfiedLinkError("Missing symbol in librhodium_metal.dylib: " + name));
        FunctionDescriptor fd = ret == null ? FunctionDescriptor.ofVoid(args) : FunctionDescriptor.of(ret, args);
        return LINKER.downcallHandle(sym, fd);
    }

    private static void bindAll() {
        ctxCreate = fn("rhodium_ctx_create", ADDRESS, ADDRESS, JAVA_INT);
        ctxCreateWithMode = fn("rhodium_ctx_create_with_mode", ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
        ctxDestroy = fn("rhodium_ctx_destroy", null, ADDRESS);
        ctxDeviceName = fn("rhodium_ctx_device_name", null, ADDRESS, ADDRESS, JAVA_INT);
        ctxLimits = fn("rhodium_ctx_limits", null, ADDRESS, ADDRESS);
        ctxResidencyCount = fn("rhodium_ctx_residency_count", JAVA_LONG, ADDRESS);
        ctxCompletedSubmit = fn("rhodium_ctx_completed_submit", JAVA_LONG, ADDRESS);
        ctxLastGpuTimeNs = fn("rhodium_ctx_last_gpu_time_ns", JAVA_LONG, ADDRESS);
        ctxWaitSubmit = fn("rhodium_ctx_wait_submit", JAVA_BOOLEAN, ADDRESS, JAVA_LONG, JAVA_LONG);
        poolPush = fn("rhodium_pool_push", ADDRESS);
        poolPop = fn("rhodium_pool_pop", null, ADDRESS);
        release = fn("rhodium_release", null, ADDRESS);
        setLabel = fn("rhodium_set_label", null, ADDRESS, ADDRESS);

        bufferCreate = fn("rhodium_buffer_create", ADDRESS, ADDRESS, JAVA_LONG, JAVA_BOOLEAN);
        bufferContents = fn("rhodium_buffer_contents", ADDRESS, ADDRESS);
        bufferGpuAddress = fn("rhodium_buffer_gpu_address", JAVA_LONG, ADDRESS);

        textureCreate = fn("rhodium_texture_create", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        textureView = fn("rhodium_texture_view", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        textureBufferView = fn("rhodium_texture_buffer_view", ADDRESS,
            ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT);
        textureBufferAlignment = fn("rhodium_texture_buffer_alignment", JAVA_LONG, ADDRESS, JAVA_INT);
        samplerCreate = fn("rhodium_sampler_create", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT, JAVA_INT, JAVA_INT);

        binaryArchiveOpen = fn("rhodium_binary_archive_open", JAVA_BOOLEAN, ADDRESS, ADDRESS);
        binaryArchiveSave = fn("rhodium_binary_archive_save", JAVA_BOOLEAN, ADDRESS);
        libraryCreate = fn("rhodium_library_create", ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
        pipelineCreate = fn("rhodium_pipeline_create", ADDRESS,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT);
        computePipelineCreate = fn("rhodium_compute_pipeline_create", ADDRESS,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT);
        depthStateCreate = fn("rhodium_depth_state_create", ADDRESS, ADDRESS, JAVA_INT, JAVA_BOOLEAN);

        frameBegin = fn("rhodium_frame_begin", ADDRESS, ADDRESS);
        frameCommit = fn("rhodium_frame_commit", null, ADDRESS, JAVA_LONG);
        frameWaitCompleted = fn("rhodium_frame_wait_completed", null, ADDRESS);
        blitCopyBuffer = fn("rhodium_blit_copy_buffer", null, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_LONG);
        blitFillBuffer = fn("rhodium_blit_fill_buffer", null, ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT);
        clearStorageTexture = fn("rhodium_clear_storage_texture", null, ADDRESS, ADDRESS);
        blitBufferToTexture = fn("rhodium_blit_buffer_to_texture", null,
            ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS,
            JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        blitTextureToBuffer = fn("rhodium_blit_texture_to_buffer", null,
            ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG);
        blitTextureToTexture = fn("rhodium_blit_texture_to_texture", null,
            ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        blitGenerateMipmaps = fn("rhodium_blit_generate_mipmaps", null, ADDRESS, ADDRESS);
        clearTexture = fn("rhodium_clear_texture", null,
            ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_DOUBLE, JAVA_BOOLEAN);
        clearRegion = fn("rhodium_clear_region", null,
            ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
            JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT);

        passBegin = fn("rhodium_pass_begin", ADDRESS,
            ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_DOUBLE, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        passBeginEx = fn("rhodium_pass_begin_ex", ADDRESS,
            ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_DOUBLE, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_BOOLEAN);
        passEnd = fn("rhodium_pass_end", null, ADDRESS);
        passPushDebug = fn("rhodium_pass_push_debug", null, ADDRESS, ADDRESS);
        passPopDebug = fn("rhodium_pass_pop_debug", null, ADDRESS);
        passSetPipeline = fn("rhodium_pass_set_pipeline", null,
            ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_BOOLEAN, JAVA_BOOLEAN, JAVA_FLOAT, JAVA_FLOAT, JAVA_BOOLEAN);
        passSetViewport = fn("rhodium_pass_set_viewport", null,
            ADDRESS, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE);
        passSetScissor = fn("rhodium_pass_set_scissor", null, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        passSetVertexBuffer = fn("rhodium_pass_set_vertex_buffer", null, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG);
        passBindBuffer = fn("rhodium_pass_bind_buffer", null, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG);
        passBindTexture = fn("rhodium_pass_bind_texture", null, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS);
        passBindSampler = fn("rhodium_pass_bind_sampler", null, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS);
        passBindBatch = fn("rhodium_pass_bind_batch", null,
            ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG,
            JAVA_INT, ADDRESS, ADDRESS, ADDRESS,
            JAVA_INT, ADDRESS, ADDRESS, ADDRESS);
        passSetBytes = fn("rhodium_pass_set_bytes", null, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT);
        passDraw = fn("rhodium_pass_draw", null, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        passDrawIndexed = fn("rhodium_pass_draw_indexed", null,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT);
        passMultiDraw = fn("rhodium_pass_multi_draw", null,
            ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT);
        passMultiDrawIndexed = fn("rhodium_pass_multi_draw_indexed", null,
            ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT);
        passDrawIndirect = fn("rhodium_pass_draw_indirect", null, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT);
        passDrawIndexedIndirect = fn("rhodium_pass_draw_indexed_indirect", null,
            ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT);

        computeBegin = fn("rhodium_compute_begin", ADDRESS, ADDRESS);
        computeSetPipeline = fn("rhodium_compute_set_pipeline", null, ADDRESS, ADDRESS);
        computeBindBuffer = fn("rhodium_compute_bind_buffer", null, ADDRESS, JAVA_INT, ADDRESS, JAVA_LONG);
        computeBindTexture = fn("rhodium_compute_bind_texture", null, ADDRESS, JAVA_INT, ADDRESS);
        computeBindSampler = fn("rhodium_compute_bind_sampler", null, ADDRESS, JAVA_INT, ADDRESS);
        computeBindAccel = fn("rhodium_compute_bind_accel", null, ADDRESS, JAVA_INT, ADDRESS);
        computeUseResource = fn("rhodium_compute_use_resource", null, ADDRESS, ADDRESS, JAVA_BOOLEAN);
        computeSetBytes = fn("rhodium_compute_set_bytes", null, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
        computeDispatch = fn("rhodium_compute_dispatch", null,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        computeEnd = fn("rhodium_compute_end", null, ADDRESS);

        accelBuildBlas = fn("rhodium_accel_build_blas", ADDRESS,
            ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_BOOLEAN);
        accelBuildTlas = fn("rhodium_accel_build_tlas", ADDRESS,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT);

        layerSetup = fn("rhodium_layer_setup", null, ADDRESS, ADDRESS);
        layerConfigure = fn("rhodium_layer_configure", null, ADDRESS, JAVA_INT, JAVA_INT, JAVA_BOOLEAN);
        layerDisplayTiming = fn("rhodium_layer_display_timing", null, ADDRESS);
        layerNextDrawable = fn("rhodium_layer_next_drawable", ADDRESS, ADDRESS, JAVA_INT);
        layerPrefetchDrawable = fn("rhodium_layer_prefetch_drawable", null, ADDRESS, JAVA_INT);
        presentBlit = fn("rhodium_present_blit", null, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_DOUBLE);

        mfxSpatialCreate = fn("rhodium_mfx_spatial_create", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        mfxSpatialEncode = fn("rhodium_mfx_spatial_encode", JAVA_BOOLEAN, ADDRESS, ADDRESS, ADDRESS, ADDRESS);
        mfxTemporalCreate = fn("rhodium_mfx_temporal_create", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        mfxTemporalEncode = fn("rhodium_mfx_temporal_encode", JAVA_BOOLEAN,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_FLOAT, JAVA_FLOAT, JAVA_BOOLEAN, JAVA_BOOLEAN);
        mfxFrameGenCreate = fn("rhodium_mfx_framegen_create", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        mfxFrameGenEncode = fn("rhodium_mfx_framegen_encode", JAVA_BOOLEAN,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_BOOLEAN,
            JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_BOOLEAN, JAVA_BOOLEAN);
        mfxDenoisedCreate = fn("rhodium_mfx_denoised_create", ADDRESS,
            ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
            JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
        mfxDenoisedEncode = fn("rhodium_mfx_denoised_encode", JAVA_BOOLEAN,
            ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS,
            ADDRESS, ADDRESS, JAVA_FLOAT, JAVA_FLOAT, JAVA_BOOLEAN, JAVA_BOOLEAN);
    }

    private static MemorySegment ptr(long address) {
        return address == 0L ? MemorySegment.NULL : MemorySegment.ofAddress(address);
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) return re;
        if (t instanceof Error err) throw err;
        return new RuntimeException(t);
    }

    // ---- Context & Lifecycle ----

    public static long contextCreate() {
        return contextCreate(MetalConst.API_AUTO);
    }

    public static long contextCreate(int apiMode) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment errBuf = arena.allocate(512);
            MemorySegment res = (MemorySegment) ctxCreateWithMode.invokeExact(apiMode, errBuf, 512);
            if (res.address() == 0L) {
                throw new IllegalStateException("Metal device creation failed: " + errBuf.getString(0));
            }
            return res.address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long contextResidencyCount(long ctx) {
        if (ctx == 0L) return 0L;
        try {
            return (long) ctxResidencyCount.invokeExact(ptr(ctx));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void contextDestroy(long ctx) {
        if (ctx == 0L) return;
        try {
            ctxDestroy.invokeExact(ptr(ctx));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static String contextDeviceName(long ctx) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(256);
            ctxDeviceName.invokeExact(ptr(ctx), buf, 256);
            return buf.getString(0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long[] contextLimits(long ctx) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(JAVA_LONG, 6);
            ctxLimits.invokeExact(ptr(ctx), out);
            return out.toArray(JAVA_LONG);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long contextCompletedSubmit(long ctx) {
        try {
            return (long) ctxCompletedSubmit.invokeExact(ptr(ctx));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long contextLastGpuTimeNs(long ctx) {
        try {
            return (long) ctxLastGpuTimeNs.invokeExact(ptr(ctx));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean contextWaitSubmit(long ctx, long submitIndex, long timeoutNs) {
        try {
            return (boolean) ctxWaitSubmit.invokeExact(ptr(ctx), submitIndex, timeoutNs);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long poolPush() {
        try {
            return ((MemorySegment) poolPush.invokeExact()).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void poolPop(long token) {
        if (token == 0L) return;
        try {
            poolPop.invokeExact(ptr(token));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void release(long handle) {
        if (handle == 0L) return;
        try {
            release.invokeExact(ptr(handle));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void setLabel(long handle, String label) {
        if (handle == 0L || label == null || label.isEmpty()) return;
        try (Arena arena = Arena.ofConfined()) {
            setLabel.invokeExact(ptr(handle), arena.allocateFrom(label));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Buffers ----

    public static long bufferCreate(long ctx, long size, boolean gpuOnly) {
        try {
            return ((MemorySegment) bufferCreate.invokeExact(ptr(ctx), size, gpuOnly)).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long bufferContents(long buffer) {
        try {
            return ((MemorySegment) bufferContents.invokeExact(ptr(buffer))).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long bufferGpuAddress(long buffer) {
        try {
            return (long) bufferGpuAddress.invokeExact(ptr(buffer));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Textures & Samplers ----

    public static long textureCreate(
        long ctx, int format, int width, int height, int depthOrLayers, int mipLevels, int texType, int usage
    ) {
        try {
            return ((MemorySegment) textureCreate.invokeExact(
                ptr(ctx), format, width, height, depthOrLayers, mipLevels, texType, usage
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long textureView(long texture, int format, int baseMip, int mipCount, int baseLayer, int layerCount) {
        try {
            return ((MemorySegment) textureView.invokeExact(
                ptr(texture), format, baseMip, mipCount, baseLayer, layerCount
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long textureBufferView(long buffer, long offset, long length, int format) {
        try {
            return ((MemorySegment) textureBufferView.invokeExact(ptr(buffer), offset, length, format)).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long textureBufferAlignment(long ctx, int format) {
        try {
            return (long) textureBufferAlignment.invokeExact(ptr(ctx), format);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long samplerCreate(
        long ctx, int addrU, int addrV, int addrW,
        int minFilter, int magFilter, int mipFilter,
        float maxLod, int maxAniso, int compareFunc
    ) {
        try {
            return ((MemorySegment) samplerCreate.invokeExact(
                ptr(ctx), addrU, addrV, addrW, minFilter, magFilter, mipFilter, maxLod, maxAniso, compareFunc
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Shaders, Binary Archives & Pipelines ----

    public static boolean binaryArchiveOpen(long ctx, String path) {
        if (ctx == 0L || path == null || path.isEmpty()) return false;
        try (Arena arena = Arena.ofConfined()) {
            return (boolean) binaryArchiveOpen.invokeExact(ptr(ctx), arena.allocateFrom(path));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean binaryArchiveSave(long ctx) {
        if (ctx == 0L) return false;
        try {
            return (boolean) binaryArchiveSave.invokeExact(ptr(ctx));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long libraryCreate(long ctx, String mslSource, int mathMode) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment errBuf = arena.allocate(4096);
            MemorySegment res = (MemorySegment) libraryCreate.invokeExact(
                ptr(ctx), arena.allocateFrom(mslSource), mathMode, errBuf, 4096
            );
            if (res.address() == 0L) {
                throw new IllegalStateException("Metal shader compilation failed: " + errBuf.getString(0));
            }
            return res.address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long pipelineCreate(
        long ctx, long vertLib, String vertEntry, long fragLib, String fragEntry, int[] desc, String label
    ) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment descSeg = arena.allocateFrom(JAVA_INT, desc);
            MemorySegment errBuf = arena.allocate(4096);
            MemorySegment fragEntrySeg = (fragEntry == null || fragEntry.isEmpty())
                ? MemorySegment.NULL : arena.allocateFrom(fragEntry);
            MemorySegment labelSeg = (label == null || label.isEmpty())
                ? MemorySegment.NULL : arena.allocateFrom(label);
            MemorySegment res = (MemorySegment) pipelineCreate.invokeExact(
                ptr(ctx), ptr(vertLib), arena.allocateFrom(vertEntry),
                ptr(fragLib), fragEntrySeg, descSeg, desc.length, labelSeg, errBuf, 4096
            );
            if (res.address() == 0L) {
                throw new IllegalStateException("Metal pipeline creation failed (" + label + "): " + errBuf.getString(0));
            }
            return res.address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long computePipelineCreate(long ctx, long lib, String entry, String label) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment errBuf = arena.allocate(4096);
            MemorySegment labelSeg = (label == null || label.isEmpty())
                ? MemorySegment.NULL : arena.allocateFrom(label);
            MemorySegment res = (MemorySegment) computePipelineCreate.invokeExact(
                ptr(ctx), ptr(lib), arena.allocateFrom(entry), labelSeg, errBuf, 4096
            );
            if (res.address() == 0L) {
                throw new IllegalStateException("Metal compute pipeline creation failed (" + label + "): " + errBuf.getString(0));
            }
            return res.address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long depthStateCreate(long ctx, int compareFunc, boolean writeEnabled) {
        try {
            return ((MemorySegment) depthStateCreate.invokeExact(ptr(ctx), compareFunc, writeEnabled)).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Frame, Blits & Clears ----

    public static long frameBegin(long ctx) {
        try {
            return ((MemorySegment) frameBegin.invokeExact(ptr(ctx))).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void frameCommit(long frame, long submitIndex) {
        try {
            frameCommit.invokeExact(ptr(frame), submitIndex);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void frameWaitCompleted(long frame) {
        try {
            frameWaitCompleted.invokeExact(ptr(frame));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void blitCopyBuffer(long frame, long src, long srcOff, long dst, long dstOff, long size) {
        try {
            blitCopyBuffer.invokeExact(ptr(frame), ptr(src), srcOff, ptr(dst), dstOff, size);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void blitBufferToTexture(
        long frame, long srcBuf, long srcOff, long bytesPerRow, long bytesPerImage,
        long dstTex, int mip, int slice, int dstX, int dstY, int dstZ, int w, int h, int d
    ) {
        try {
            blitBufferToTexture.invokeExact(
                ptr(frame), ptr(srcBuf), srcOff, bytesPerRow, bytesPerImage,
                ptr(dstTex), mip, slice, dstX, dstY, dstZ, w, h, d
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void blitTextureToBuffer(
        long frame, long srcTex, int mip, int slice, int srcX, int srcY, int w, int h,
        long dstBuf, long dstOff, long bytesPerRow
    ) {
        try {
            blitTextureToBuffer.invokeExact(
                ptr(frame), ptr(srcTex), mip, slice, srcX, srcY, w, h, ptr(dstBuf), dstOff, bytesPerRow
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void blitTextureToTexture(
        long frame, long srcTex, int srcMip, int srcSlice, int srcX, int srcY,
        long dstTex, int dstMip, int dstSlice, int dstX, int dstY, int w, int h
    ) {
        try {
            blitTextureToTexture.invokeExact(
                ptr(frame), ptr(srcTex), srcMip, srcSlice, srcX, srcY,
                ptr(dstTex), dstMip, dstSlice, dstX, dstY, w, h
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void blitGenerateMipmaps(long frame, long tex) {
        try {
            blitGenerateMipmaps.invokeExact(ptr(frame), ptr(tex));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void clearTexture(
        long frame, long tex, int mip, int slice, float r, float g, float b, float a, double depth, boolean isDepth
    ) {
        try {
            clearTexture.invokeExact(ptr(frame), ptr(tex), mip, slice, r, g, b, a, depth, isDepth);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void blitFillBuffer(long frame, long buf, long offset, long size, int value) {
        try {
            blitFillBuffer.invokeExact(ptr(frame), ptr(buf), offset, size, value);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void clearStorageTexture(long frame, long tex) {
        try {
            clearStorageTexture.invokeExact(ptr(frame), ptr(tex));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void clearRegion(
        long frame, long colorTex, long depthTex, int mip, int x, int y, int w, int h,
        float r, float g, float b, float a, float depth
    ) {
        try {
            clearRegion.invokeExact(ptr(frame), ptr(colorTex), ptr(depthTex), mip, x, y, w, h, r, g, b, a, depth);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Render Pass ----

    public static long passBegin(
        long frame,
        long[] colorTexs,
        int[] colorMips,
        int[] colorLoadOps,
        float[] clearRgba,
        long depthTex,
        int depthLoadOp,
        double clearDepth,
        int stencilLoadOp,
        int clearStencil,
        int width,
        int height
    ) {
        return passBegin(
            frame, colorTexs, colorMips, colorLoadOps, null, clearRgba,
            depthTex, depthLoadOp, MetalConst.STORE_STORE, clearDepth,
            stencilLoadOp, MetalConst.STORE_STORE, clearStencil, width, height
        );
    }

    public static long passBegin(
        long frame,
        long[] colorTexs,
        int[] colorMips,
        int[] colorLoadOps,
        int[] colorStoreOps,
        float[] clearRgba,
        long depthTex,
        int depthLoadOp,
        int depthStoreOp,
        double clearDepth,
        int stencilLoadOp,
        int stencilStoreOp,
        int clearStencil,
        int width,
        int height
    ) {
        return passBeginEx(
            frame, colorTexs != null ? colorTexs.length : 0,
            colorTexs, colorMips, colorLoadOps, colorStoreOps, clearRgba,
            depthTex, depthLoadOp, depthStoreOp, clearDepth,
            stencilLoadOp, stencilStoreOp, clearStencil, width, height, true
        );
    }

    public static long passBeginEx(
        long frame,
        int colorCount,
        long[] colorTexs,
        int[] colorMips,
        int[] colorLoadOps,
        int[] colorStoreOps,
        float[] clearRgba,
        long depthTex,
        int depthLoadOp,
        int depthStoreOp,
        double clearDepth,
        int stencilLoadOp,
        int stencilStoreOp,
        int clearStencil,
        int width,
        int height,
        boolean vertexReadsGpu
    ) {
        try {
            int count = (colorTexs != null && colorCount > 0) ? Math.min(8, Math.min(colorCount, colorTexs.length)) : 0;
            PassScratch s = PASS_SCRATCH.get();
            MemorySegment texSeg = MemorySegment.NULL;
            MemorySegment mipSeg = MemorySegment.NULL;
            MemorySegment loadSeg = MemorySegment.NULL;
            MemorySegment storeSeg = MemorySegment.NULL;
            MemorySegment clearSeg = MemorySegment.NULL;
            if (count > 0) {
                texSeg = s.colorTexs;
                for (int i = 0; i < count; i++) {
                    texSeg.setAtIndex(ADDRESS, i, ptr(colorTexs[i]));
                }
                if (colorMips != null && colorMips.length >= count) {
                    mipSeg = s.colorMips;
                    for (int i = 0; i < count; i++) mipSeg.setAtIndex(JAVA_INT, i, colorMips[i]);
                }
                if (colorLoadOps != null && colorLoadOps.length >= count) {
                    loadSeg = s.colorLoads;
                    for (int i = 0; i < count; i++) loadSeg.setAtIndex(JAVA_INT, i, colorLoadOps[i]);
                }
                if (colorStoreOps != null && colorStoreOps.length >= count) {
                    storeSeg = s.colorStores;
                    for (int i = 0; i < count; i++) storeSeg.setAtIndex(JAVA_INT, i, colorStoreOps[i]);
                }
                if (clearRgba != null && clearRgba.length >= count * 4) {
                    clearSeg = s.clearRgba;
                    int n = count * 4;
                    for (int i = 0; i < n; i++) clearSeg.setAtIndex(JAVA_FLOAT, i, clearRgba[i]);
                }
            }

            return ((MemorySegment) passBeginEx.invokeExact(
                ptr(frame), count, texSeg, mipSeg, loadSeg, storeSeg, clearSeg,
                ptr(depthTex), depthLoadOp, depthStoreOp, clearDepth,
                stencilLoadOp, stencilStoreOp, clearStencil, width, height, vertexReadsGpu
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passEnd(long enc) {
        try {
            passEnd.invokeExact(ptr(enc));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passPushDebug(long enc, String label) {
        try (Arena arena = Arena.ofConfined()) {
            passPushDebug.invokeExact(ptr(enc), arena.allocateFrom(label));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passPopDebug(long enc) {
        try {
            passPopDebug.invokeExact(ptr(enc));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passSetPipeline(
        long enc, long pso, long depthState, int cullMode, boolean frontCcw,
        boolean wireframe, float depthBias, float slopeScale, boolean depthClamp
    ) {
        try {
            passSetPipeline.invokeExact(
                ptr(enc), ptr(pso), ptr(depthState), cullMode, frontCcw, wireframe, depthBias, slopeScale, depthClamp
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passSetViewport(long enc, double x, double y, double w, double h, double zNear, double zFar) {
        try {
            passSetViewport.invokeExact(ptr(enc), x, y, w, h, zNear, zFar);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passSetScissor(long enc, int x, int y, int w, int h) {
        try {
            passSetScissor.invokeExact(ptr(enc), x, y, w, h);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passSetVertexBuffer(long enc, int slot, long buffer, long offset) {
        try {
            passSetVertexBuffer.invokeExact(ptr(enc), slot, ptr(buffer), offset);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passBindBuffer(long enc, int stages, int slot, long buffer, long offset) {
        try {
            passBindBuffer.invokeExact(ptr(enc), stages, slot, ptr(buffer), offset);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passBindTexture(long enc, int stages, int slot, long texture) {
        try {
            passBindTexture.invokeExact(ptr(enc), stages, slot, ptr(texture));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passBindSampler(long enc, int stages, int slot, long sampler) {
        try {
            passBindSampler.invokeExact(ptr(enc), stages, slot, ptr(sampler));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passBindBatch(
        long enc,
        int uboStages, long uboBuf, long uboOff,
        int texCount, int[] texStages, int[] texSlots, long[] texHandles,
        int smpCount, int[] smpStages, int[] smpSlots, long[] smpHandles
    ) {
        try {
            PassScratch s = PASS_SCRATCH.get();
            int tc = Math.min(64, Math.max(0, texCount));
            int sc = Math.min(16, Math.max(0, smpCount));
            MemorySegment tsSeg = MemorySegment.NULL;
            MemorySegment tslSeg = MemorySegment.NULL;
            MemorySegment thSeg = MemorySegment.NULL;
            if (tc > 0) {
                tsSeg = s.texStages;
                tslSeg = s.texSlots;
                thSeg = s.texHandles;
                for (int i = 0; i < tc; i++) {
                    tsSeg.setAtIndex(JAVA_INT, i, texStages[i]);
                    tslSeg.setAtIndex(JAVA_INT, i, texSlots[i]);
                    thSeg.setAtIndex(ADDRESS, i, ptr(texHandles[i]));
                }
            }
            MemorySegment ssSeg = MemorySegment.NULL;
            MemorySegment sslSeg = MemorySegment.NULL;
            MemorySegment shSeg = MemorySegment.NULL;
            if (sc > 0) {
                ssSeg = s.smpStages;
                sslSeg = s.smpSlots;
                shSeg = s.smpHandles;
                for (int i = 0; i < sc; i++) {
                    ssSeg.setAtIndex(JAVA_INT, i, smpStages[i]);
                    sslSeg.setAtIndex(JAVA_INT, i, smpSlots[i]);
                    shSeg.setAtIndex(ADDRESS, i, ptr(smpHandles[i]));
                }
            }
            passBindBatch.invokeExact(
                ptr(enc), uboStages, ptr(uboBuf), uboOff,
                tc, tsSeg, tslSeg, thSeg,
                sc, ssSeg, sslSeg, shSeg
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passSetBytes(long enc, int stages, int slot, MemorySegment data, int len) {
        try {
            passSetBytes.invokeExact(ptr(enc), stages, slot, data, len);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passDraw(long enc, int prim, int vertexStart, int vertexCount, int instanceCount, int baseInstance) {
        try {
            passDraw.invokeExact(ptr(enc), prim, vertexStart, vertexCount, instanceCount, baseInstance);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passDrawIndexed(
        long enc, int prim, int indexCount, int indexType, long indexBuf, long indexOffset,
        int instanceCount, int baseVertex, int baseInstance
    ) {
        try {
            passDrawIndexed.invokeExact(
                ptr(enc), prim, indexCount, indexType, ptr(indexBuf), indexOffset, instanceCount, baseVertex, baseInstance
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passMultiDraw(
        long enc, int prim, long paramsAddr, int drawCount, int instanceCount, int baseInstance
    ) {
        try {
            passMultiDraw.invokeExact(ptr(enc), prim, ptr(paramsAddr), drawCount, instanceCount, baseInstance);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passMultiDrawIndexed(
        long enc, int prim, int indexType, long indexBuf, long paramsAddr,
        int drawCount, int instanceCount, int baseInstance
    ) {
        try {
            passMultiDrawIndexed.invokeExact(
                ptr(enc), prim, indexType, ptr(indexBuf), ptr(paramsAddr), drawCount, instanceCount, baseInstance
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passDrawIndirect(long enc, int prim, long argBuf, long argOffset, int drawCount, int stride) {
        try {
            passDrawIndirect.invokeExact(ptr(enc), prim, ptr(argBuf), argOffset, drawCount, stride);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void passDrawIndexedIndirect(
        long enc, int prim, int indexType, long indexBuf, long indexOffset, long argBuf, long argOffset,
        int drawCount, int stride
    ) {
        try {
            passDrawIndexedIndirect.invokeExact(
                ptr(enc), prim, indexType, ptr(indexBuf), indexOffset, ptr(argBuf), argOffset, drawCount, stride
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Compute Pass ----

    public static long computeBegin(long frame) {
        try {
            return ((MemorySegment) computeBegin.invokeExact(ptr(frame))).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeSetPipeline(long enc, long pso) {
        try {
            computeSetPipeline.invokeExact(ptr(enc), ptr(pso));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeBindBuffer(long enc, int slot, long buffer, long offset) {
        try {
            computeBindBuffer.invokeExact(ptr(enc), slot, ptr(buffer), offset);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeBindTexture(long enc, int slot, long texture) {
        try {
            computeBindTexture.invokeExact(ptr(enc), slot, ptr(texture));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeBindSampler(long enc, int slot, long sampler) {
        try {
            computeBindSampler.invokeExact(ptr(enc), slot, ptr(sampler));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeBindAccel(long enc, int slot, long accel) {
        try {
            computeBindAccel.invokeExact(ptr(enc), slot, ptr(accel));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeUseResource(long enc, long resource, boolean writable) {
        try {
            computeUseResource.invokeExact(ptr(enc), ptr(resource), writable);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Hardware Ray Tracing Acceleration Structures ----

    public static long accelBuildBlas(
        long frame,
        long vertexBuf,
        long vertexOffset,
        int vertexStride,
        int vertexFormat,
        long indexBuf,
        long indexOffset,
        int indexType,
        int triangleCount,
        boolean opaque
    ) {
        try {
            return ((MemorySegment) accelBuildBlas.invokeExact(
                ptr(frame), ptr(vertexBuf), vertexOffset, vertexStride, vertexFormat,
                ptr(indexBuf), indexOffset, indexType, triangleCount, opaque
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long accelBuildTlas(
        long frame,
        long[] blasHandles,
        float[] transforms12,
        int[] masks,
        int[] userIds,
        int instanceCount
    ) {
        if (blasHandles == null || instanceCount <= 0) return 0L;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment blasSeg = arena.allocate(ADDRESS, instanceCount);
            for (int i = 0; i < instanceCount; i++) {
                blasSeg.setAtIndex(ADDRESS, i, ptr(blasHandles[i]));
            }
            MemorySegment xfSeg = MemorySegment.NULL;
            if (transforms12 != null && transforms12.length >= instanceCount * 12) {
                xfSeg = arena.allocate(JAVA_FLOAT, (long) instanceCount * 12L);
                MemorySegment.copy(transforms12, 0, xfSeg, JAVA_FLOAT, 0, instanceCount * 12);
            }
            MemorySegment maskSeg = MemorySegment.NULL;
            if (masks != null && masks.length >= instanceCount) {
                maskSeg = arena.allocate(JAVA_INT, instanceCount);
                MemorySegment.copy(masks, 0, maskSeg, JAVA_INT, 0, instanceCount);
            }
            MemorySegment idSeg = MemorySegment.NULL;
            if (userIds != null && userIds.length >= instanceCount) {
                idSeg = arena.allocate(JAVA_INT, instanceCount);
                MemorySegment.copy(userIds, 0, idSeg, JAVA_INT, 0, instanceCount);
            }
            return ((MemorySegment) accelBuildTlas.invokeExact(
                ptr(frame), blasSeg, xfSeg, maskSeg, idSeg, instanceCount
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeSetBytes(long enc, int slot, MemorySegment data, int len) {
        try {
            computeSetBytes.invokeExact(ptr(enc), slot, data, len);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeDispatch(
        long enc, int groupsX, int groupsY, int groupsZ, int threadsX, int threadsY, int threadsZ
    ) {
        try {
            computeDispatch.invokeExact(ptr(enc), groupsX, groupsY, groupsZ, threadsX, threadsY, threadsZ);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void computeEnd(long enc) {
        try {
            computeEnd.invokeExact(ptr(enc));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- Surface & Present ----

    public static void layerSetup(long ctx, long layer) {
        try {
            layerSetup.invokeExact(ptr(ctx), ptr(layer));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void layerConfigure(long layer, int width, int height, boolean vsync) {
        try {
            layerConfigure.invokeExact(ptr(layer), width, height, vsync);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static double[] layerDisplayTiming() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(JAVA_DOUBLE, 3);
            layerDisplayTiming.invokeExact(out);
            return out.toArray(JAVA_DOUBLE);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long layerNextDrawable(long layer, int timeoutMs) {
        try {
            return ((MemorySegment) layerNextDrawable.invokeExact(ptr(layer), timeoutMs)).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void layerPrefetchDrawable(long layer, int timeoutMs) {
        try {
            layerPrefetchDrawable.invokeExact(ptr(layer), timeoutMs);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void presentBlit(long frame, long drawable, long srcTex, int width, int height, double minDuration) {
        try {
            presentBlit.invokeExact(ptr(frame), ptr(drawable), ptr(srcTex), width, height, minDuration);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- MetalFX ----

    public static long mfxSpatialCreate(
        long ctx, int inW, int inH, int outW, int outH, int inFmt, int outFmt, int colorMode
    ) {
        try {
            return ((MemorySegment) mfxSpatialCreate.invokeExact(
                ptr(ctx), inW, inH, outW, outH, inFmt, outFmt, colorMode
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean mfxSpatialEncode(long frame, long scaler, long inTex, long outTex) {
        try {
            return (boolean) mfxSpatialEncode.invokeExact(ptr(frame), ptr(scaler), ptr(inTex), ptr(outTex));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long mfxTemporalCreate(
        long ctx, int inW, int inH, int outW, int outH,
        int colorFmt, int depthFmt, int motionFmt, int reactiveFmt, int outFmt
    ) {
        try {
            return ((MemorySegment) mfxTemporalCreate.invokeExact(
                ptr(ctx), inW, inH, outW, outH, colorFmt, depthFmt, motionFmt, reactiveFmt, outFmt
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean mfxTemporalEncode(
        long frame, long scaler, long colorTex, long depthTex, long motionTex, long reactiveTex, long outTex,
        float jitterX, float jitterY, boolean depthReversed, boolean reset
    ) {
        try {
            return (boolean) mfxTemporalEncode.invokeExact(
                ptr(frame), ptr(scaler), ptr(colorTex), ptr(depthTex), ptr(motionTex), ptr(reactiveTex), ptr(outTex),
                jitterX, jitterY, depthReversed, reset
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long mfxFrameGenCreate(
        long ctx, int inW, int inH, int outW, int outH,
        int colorFmt, int depthFmt, int motionFmt, int outFmt, int uiFmt
    ) {
        try {
            return ((MemorySegment) mfxFrameGenCreate.invokeExact(
                ptr(ctx), inW, inH, outW, outH, colorFmt, depthFmt, motionFmt, outFmt, uiFmt
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean mfxFrameGenEncode(
        long frame, long fg, long colorTex, long prevColorTex, long depthTex, long motionTex, long outTex,
        long uiTex, boolean uiComposited,
        float deltaTime, float nearPlane, float farPlane, float fovDeg, float aspect, boolean depthReversed, boolean reset
    ) {
        try {
            return (boolean) mfxFrameGenEncode.invokeExact(
                ptr(frame), ptr(fg), ptr(colorTex), ptr(prevColorTex), ptr(depthTex), ptr(motionTex), ptr(outTex),
                ptr(uiTex), uiComposited,
                deltaTime, nearPlane, farPlane, fovDeg, aspect, depthReversed, reset
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static long mfxDenoisedCreate(
        long ctx, int inW, int inH, int outW, int outH,
        int colorFmt, int depthFmt, int motionFmt,
        int diffuseAlbedoFmt, int specularAlbedoFmt, int normalFmt, int roughnessFmt,
        int specularHitDistFmt, int reactiveFmt, int outFmt
    ) {
        try {
            return ((MemorySegment) mfxDenoisedCreate.invokeExact(
                ptr(ctx), inW, inH, outW, outH,
                colorFmt, depthFmt, motionFmt,
                diffuseAlbedoFmt, specularAlbedoFmt, normalFmt, roughnessFmt,
                specularHitDistFmt, reactiveFmt, outFmt
            )).address();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean mfxDenoisedEncode(
        long frame, long scaler,
        long colorTex, long depthTex, long motionTex,
        long diffuseAlbedoTex, long specularAlbedoTex, long normalTex, long roughnessTex,
        long specularHitDistTex, long reactiveTex, long outTex,
        float[] worldToView16, float[] viewToClip16,
        float jitterX, float jitterY, boolean depthReversed, boolean reset
    ) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment w2vSeg = MemorySegment.NULL;
            if (worldToView16 != null && worldToView16.length >= 16) {
                w2vSeg = arena.allocate(JAVA_FLOAT, 16);
                MemorySegment.copy(worldToView16, 0, w2vSeg, JAVA_FLOAT, 0, 16);
            }
            MemorySegment v2cSeg = MemorySegment.NULL;
            if (viewToClip16 != null && viewToClip16.length >= 16) {
                v2cSeg = arena.allocate(JAVA_FLOAT, 16);
                MemorySegment.copy(viewToClip16, 0, v2cSeg, JAVA_FLOAT, 0, 16);
            }
            return (boolean) mfxDenoisedEncode.invokeExact(
                ptr(frame), ptr(scaler),
                ptr(colorTex), ptr(depthTex), ptr(motionTex),
                ptr(diffuseAlbedoTex), ptr(specularAlbedoTex), ptr(normalTex), ptr(roughnessTex),
                ptr(specularHitDistTex), ptr(reactiveTex), ptr(outTex),
                w2vSeg, v2cSeg, jitterX, jitterY, depthReversed, reset
            );
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }
}
