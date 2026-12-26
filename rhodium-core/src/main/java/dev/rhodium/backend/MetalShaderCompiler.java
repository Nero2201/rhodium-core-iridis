package dev.rhodium.backend;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import dev.rhodium.nativebridge.MetalConst;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spv;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcMslConstexprSampler;
import org.lwjgl.util.spvc.SpvcMslResourceBinding;
import org.lwjgl.util.spvc.SpvcReflectedResource;

/**
 * Translates SPIR-V bytecode (from Minecraft RenderPearl or from shaderpack mods (e.g. Iridis)) into
 * Metal Shading Language 3.1 via LWJGL SPIRV-Cross.
 *
 * <p>Key features for Iris/OptiFine shaderpacks on Apple Silicon:
 * <ul>
 *   <li>Forces zero-initialization of local variables (desktop OpenGL drivers zero-init locals;
 *       Metal leaves them undefined, causing artifacts in packs like Pegasus and Bliss).</li>
 *   <li>Maps descriptors onto Rhodium Core's deterministic argument table (buffers 0..19, push constants 20,
 *       vertex buffers 21+, textures 0..63, samplers 0..15).</li>
 *   <li>Automatically folds sampler bindings past Metal's 16-sampler hardware limit into inline
 *       {@code constexpr sampler} declarations so complex packs compile without exceeding limits.</li>
 *   <li>Supports in-memory and optional disk MSL caching keyed by SHA-256 of SPIR-V + options.</li>
 * </ul>
 */
public final class MetalShaderCompiler {
    private static final int MSL_VERSION_3_1 = 30100;
    private static final int COMPILER_FINGERPRINT = 1;

    public static final int EXEC_VERTEX = 0;
    public static final int EXEC_FRAGMENT = 4;
    public static final int EXEC_COMPUTE = 5;

    public record Result(String mslSource, String entryPoint, int samplerCount, int constexprSamplersFolded) {}

    public record Options(
        int executionModel,
        String entryPoint,
        int bindingCount,
        boolean flipVertexY,
        boolean enablePointSize,
        boolean forceZeroInit,
        boolean framebufferFetchSubpass,
        int[] outputSlots,
        int[] inputSlots
    ) {
        public static Options forRenderPearl(
            ShaderType type, String entryPoint, int uniformCount, boolean points, int[] outputSlots, int[] inputSlots
        ) {
            int model = type == ShaderType.VERTEX ? EXEC_VERTEX : EXEC_FRAGMENT;
            boolean fetch = model == EXEC_FRAGMENT && inputSlots != null && inputSlots.length > 0;
            return new Options(
                model,
                entryPoint,
                Math.max(uniformCount, 16),
                model == EXEC_VERTEX,
                points,
                true,
                fetch,
                outputSlots,
                inputSlots != null ? inputSlots : new int[0]
            );
        }

        public static Options forRenderPearl(ShaderType type, String entryPoint, int uniformCount, boolean points) {
            return forRenderPearl(type, entryPoint, uniformCount, points, null, new int[0]);
        }

        public static Options forShaderPack(int executionModel, String entryPoint, int bindingCount, boolean flipY) {
            return new Options(
                executionModel,
                entryPoint,
                Math.max(bindingCount, 48),
                executionModel == EXEC_VERTEX && flipY,
                false,
                true,
                false,
                null,
                new int[0]
            );
        }
    }

    private static final Map<String, Result> MEMORY_CACHE = new ConcurrentHashMap<>();
    private static volatile Path diskCacheDir;

    private MetalShaderCompiler() {}

    public static void setDiskCacheDir(Path dir) {
        diskCacheDir = dir;
        if (dir != null) {
            try {
                Files.createDirectories(dir);
            } catch (IOException ignored) {
                // Best-effort cache directory creation.
            }
        }
    }

    public static void clearMemoryCache() {
        MEMORY_CACHE.clear();
    }

    public static Result translate(SpvModule module, int uniformCount, boolean points) {
        return translate(module, uniformCount, points, null, new int[0]);
    }

    public static Result translate(
        SpvModule module, int uniformCount, boolean points, int[] outputSlots, int[] inputSlots
    ) {
        return translate(
            module.spv(),
            Options.forRenderPearl(module.type(), module.entryPoint(), uniformCount, points, outputSlots, inputSlots)
        );
    }

    public static Result translate(ByteBuffer spirvBytes, Options opts) {
        ByteBuffer aligned = ensureDirectAligned(spirvBytes);
        String cacheKey = computeCacheKey(aligned, opts);

        Result cached = MEMORY_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Result fromDisk = readDiskCache(cacheKey);
        if (fromDisk != null) {
            MEMORY_CACHE.put(cacheKey, fromDisk);
            return fromDisk;
        }

        Result compiled = compileInternal(aligned, opts);
        MEMORY_CACHE.put(cacheKey, compiled);
        writeDiskCache(cacheKey, compiled);
        return compiled;
    }

    private static Result compileInternal(ByteBuffer spirvBytes, Options opts) {
        IntBuffer words = spirvBytes.duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        long context = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ptr = stack.callocPointer(1);
            check(Spvc.spvc_context_create(ptr), "create spvc context");
            context = ptr.get(0);

            check(Spvc.spvc_context_parse_spirv(context, words, words.remaining(), ptr), "parse SPIR-V");
            long ir = ptr.get(0);

            check(Spvc.spvc_context_create_compiler(
                context, Spvc.SPVC_BACKEND_MSL, ir, Spvc.SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, ptr
            ), "create MSL compiler");
            long compiler = ptr.get(0);

            check(Spvc.spvc_compiler_create_compiler_options(compiler, ptr), "create MSL options");
            long options = ptr.get(0);
            Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_MSL_VERSION, MSL_VERSION_3_1);
            Spvc.spvc_compiler_options_set_uint(options, Spvc.SPVC_COMPILER_OPTION_MSL_PLATFORM, Spvc.SPVC_MSL_PLATFORM_MACOS);
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_TEXTURE_BUFFER_NATIVE, true);
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_FORCE_ZERO_INITIALIZED_VARIABLES, opts.forceZeroInit());
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_BUILTIN, opts.enablePointSize());
            Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_ENABLE_POINT_SIZE_DEFAULT, opts.enablePointSize());
            if (opts.executionModel() == EXEC_VERTEX && opts.flipVertexY()) {
                Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_FLIP_VERTEX_Y, true);
            }
            if (opts.executionModel() == EXEC_FRAGMENT && opts.framebufferFetchSubpass()) {
                Spvc.spvc_compiler_options_set_bool(options, Spvc.SPVC_COMPILER_OPTION_MSL_FRAMEBUFFER_FETCH_SUBPASS, true);
            }
            check(Spvc.spvc_compiler_install_compiler_options(compiler, options), "install MSL options");

            int bindingCount = Math.min(MetalConst.MAX_TEXTURES, Math.max(1, opts.bindingCount()));
            int[] fetchSlots = new int[bindingCount];
            Arrays.fill(fetchSlots, -1);

            check(Spvc.spvc_compiler_create_shader_resources(compiler, ptr), "create shader resources");
            long resources = ptr.get(0);

            if (opts.executionModel() == EXEC_FRAGMENT && (opts.outputSlots() != null || opts.framebufferFetchSubpass())) {
                remapOutputsAndInputs(compiler, resources, stack, opts.outputSlots(), opts.inputSlots(), fetchSlots);
            }

            // Fold sampler bindings at or beyond Metal's 16-sampler hardware limit into constexpr samplers
            // so bindings 0..15 stay 1:1 with [[sampler(0..15)]] and overflow samplers never collide.
            PointerBuffer listPtr = stack.mallocPointer(1);
            PointerBuffer countPtr = stack.mallocPointer(1);
            check(Spvc.spvc_resources_get_resource_list_for_type(
                resources, Spvc.SPVC_RESOURCE_TYPE_SAMPLED_IMAGE, listPtr, countPtr
            ), "list sampled images");
            int sampledCount = (int) countPtr.get(0);
            int folded = 0;
            if (sampledCount > 0) {
                SpvcReflectedResource.Buffer sampled = SpvcReflectedResource.create(listPtr.get(0), sampledCount);
                SpvcMslConstexprSampler cs = SpvcMslConstexprSampler.calloc(stack);
                for (SpvcReflectedResource res : sampled) {
                    int descSet = Spvc.spvc_compiler_get_decoration(compiler, res.id(), Spv.SpvDecorationDescriptorSet);
                    int binding = Spvc.spvc_compiler_get_decoration(compiler, res.id(), Spv.SpvDecorationBinding);
                    if (binding >= MetalConst.MAX_SAMPLERS) {
                        Spvc.spvc_msl_constexpr_sampler_init(cs);
                        cs.coord(Spvc.SPVC_MSL_SAMPLER_COORD_NORMALIZED)
                            .min_filter(Spvc.SPVC_MSL_SAMPLER_FILTER_LINEAR)
                            .mag_filter(Spvc.SPVC_MSL_SAMPLER_FILTER_LINEAR)
                            .mip_filter(Spvc.SPVC_MSL_SAMPLER_MIP_FILTER_LINEAR)
                            .s_address(Spvc.SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE)
                            .t_address(Spvc.SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE)
                            .r_address(Spvc.SPVC_MSL_SAMPLER_ADDRESS_CLAMP_TO_EDGE);
                        Spvc.spvc_compiler_msl_remap_constexpr_sampler_by_binding(compiler, descSet, binding, cs);
                        folded++;
                    }
                }
            }

            SpvcMslResourceBinding rb = SpvcMslResourceBinding.calloc(stack);
            for (int i = 0; i < bindingCount; i++) {
                Spvc.spvc_msl_resource_binding_init(rb);
                int texSlot = (i < fetchSlots.length && fetchSlots[i] >= 0) ? fetchSlots[i] : i;
                int bufSlot = Math.min(i, MetalConst.MAX_UNIFORM_BUFFERS - 1);
                int smpSlot = Math.min(i, MetalConst.MAX_SAMPLERS - 1);
                rb.stage(opts.executionModel())
                    .desc_set(0)
                    .binding(i)
                    .msl_buffer(bufSlot)
                    .msl_texture(texSlot)
                    .msl_sampler(smpSlot);
                check(Spvc.spvc_compiler_msl_add_resource_binding(compiler, rb), "add resource binding " + i);
            }

            // Dedicated push-constant buffer slot
            Spvc.spvc_msl_resource_binding_init(rb);
            rb.stage(opts.executionModel())
                .desc_set(Spvc.SPVC_MSL_PUSH_CONSTANT_DESC_SET)
                .binding(Spvc.SPVC_MSL_PUSH_CONSTANT_BINDING)
                .msl_buffer(MetalConst.PUSH_CONSTANT_BUFFER);
            check(Spvc.spvc_compiler_msl_add_resource_binding(compiler, rb), "add push constant binding");

            check(Spvc.spvc_compiler_set_entry_point(compiler, opts.entryPoint(), opts.executionModel()), "set entry point");
            check(Spvc.spvc_compiler_compile(compiler, ptr), "compile SPIR-V to MSL");
            String mslSource = MemoryUtil.memUTF8(ptr.get(0));
            String cleansedEntry = Spvc.spvc_compiler_get_cleansed_entry_point_name(
                compiler, opts.entryPoint(), opts.executionModel()
            );
            return new Result(mslSource, cleansedEntry, sampledCount, folded);
        } finally {
            if (context != 0L) {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    private static void remapOutputsAndInputs(
        long compiler, long resources, MemoryStack stack, int[] outputSlots, int[] inputSlots, int[] fetchSlots
    ) {
        PointerBuffer list = stack.mallocPointer(1);
        PointerBuffer count = stack.mallocPointer(1);
        if (outputSlots != null) {
            check(Spvc.spvc_resources_get_resource_list_for_type(
                resources, Spvc.SPVC_RESOURCE_TYPE_STAGE_OUTPUT, list, count
            ), "list outputs");
            int n = (int) count.get(0);
            if (n > 0) {
                SpvcReflectedResource.Buffer outputs = SpvcReflectedResource.create(list.get(0), n);
                for (SpvcReflectedResource out : outputs) {
                    int loc = Spvc.spvc_compiler_get_decoration(compiler, out.id(), Spv.SpvDecorationLocation);
                    if (loc >= 0 && loc < outputSlots.length && outputSlots[loc] >= 0) {
                        Spvc.spvc_compiler_set_decoration(compiler, out.id(), Spv.SpvDecorationLocation, outputSlots[loc]);
                    }
                }
            }
        }
        if (inputSlots != null && inputSlots.length > 0) {
            check(Spvc.spvc_resources_get_resource_list_for_type(
                resources, Spvc.SPVC_RESOURCE_TYPE_SUBPASS_INPUT, list, count
            ), "list subpass inputs");
            int n = (int) count.get(0);
            if (n > 0) {
                SpvcReflectedResource.Buffer inputs = SpvcReflectedResource.create(list.get(0), n);
                for (SpvcReflectedResource in : inputs) {
                    int idx = Spvc.spvc_compiler_get_decoration(compiler, in.id(), Spv.SpvDecorationInputAttachmentIndex);
                    if (idx >= 0 && idx < inputSlots.length && inputSlots[idx] >= 0) {
                        Spvc.spvc_compiler_set_decoration(compiler, in.id(), Spv.SpvDecorationInputAttachmentIndex, inputSlots[idx]);
                        int binding = Spvc.spvc_compiler_get_decoration(compiler, in.id(), Spv.SpvDecorationBinding);
                        if (binding >= 0 && binding < fetchSlots.length) {
                            fetchSlots[binding] = inputSlots[idx];
                        }
                    }
                }
            }
        }
    }

    private static ByteBuffer ensureDirectAligned(ByteBuffer src) {
        if (src.isDirect() && src.order() == ByteOrder.LITTLE_ENDIAN && (src.remaining() & 3) == 0) {
            return src.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        }
        ByteBuffer copy = ByteBuffer.allocateDirect(src.remaining()).order(ByteOrder.LITTLE_ENDIAN);
        copy.put(src.duplicate());
        copy.flip();
        return copy;
    }

    private static String computeCacheKey(ByteBuffer spirv, Options opts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((byte) COMPILER_FINGERPRINT);
            md.update((byte) opts.executionModel());
            md.update((byte) (opts.flipVertexY() ? 1 : 0));
            md.update((byte) (opts.enablePointSize() ? 1 : 0));
            md.update((byte) (opts.forceZeroInit() ? 1 : 0));
            md.update((byte) (opts.framebufferFetchSubpass() ? 1 : 0));
            if (opts.outputSlots() != null) {
                for (int s : opts.outputSlots()) md.update((byte) (s + 2));
            }
            md.update((byte) 0x7F);
            if (opts.inputSlots() != null) {
                for (int s : opts.inputSlots()) md.update((byte) (s + 2));
            }
            md.update(opts.entryPoint().getBytes(StandardCharsets.UTF_8));
            md.update(spirv.duplicate());
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Result readDiskCache(String key) {
        Path dir = diskCacheDir;
        if (dir == null) return null;
        Path file = dir.resolve(key + ".msl");
        if (!Files.isRegularFile(file)) return null;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            int nl = raw.indexOf('\n');
            if (nl <= 0 || !raw.startsWith("//RHODIUM_ENTRY:")) return null;
            String[] header = raw.substring("//RHODIUM_ENTRY:".length(), nl).split("\\|");
            if (header.length < 3) return null;
            return new Result(raw.substring(nl + 1), header[0], Integer.parseInt(header[1]), Integer.parseInt(header[2]));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void writeDiskCache(String key, Result result) {
        Path dir = diskCacheDir;
        if (dir == null) return;
        Path file = dir.resolve(key + ".msl");
        try {
            String content = "//RHODIUM_ENTRY:" + result.entryPoint() + "|" + result.samplerCount()
                + "|" + result.constexprSamplersFolded() + "\n" + result.mslSource();
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // Best-effort cache persistence.
        }
    }

    private static void check(int result, String step) {
        if (result != Spvc.SPVC_SUCCESS) {
            throw new IllegalStateException("SPIRV-Cross failed at " + step + " (code " + result + ")");
        }
    }
}
