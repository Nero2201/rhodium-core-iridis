package dev.iridis.shaderpack.compiler;

import static org.lwjgl.util.shaderc.Shaderc.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.system.MemoryUtil;

/**
 * Thread-local LWJGL Shaderc wrapper supporting both C/GLSL preprocessing (for accurate
 * conditional OptiFine/Iris shaderpack evaluation) and GLSL 450 → Vulkan 1.2 SPIR-V compilation
 * with optional SHA-256 disk caching.
 */
public final class ShadercCompiler implements AutoCloseable {
    public enum Stage {
        VERTEX(shaderc_glsl_vertex_shader),
        FRAGMENT(shaderc_glsl_fragment_shader),
        COMPUTE(shaderc_glsl_compute_shader);

        final int shadercKind;

        Stage(int shadercKind) {
            this.shadercKind = shadercKind;
        }
    }

    private static final Map<String, byte[]> SPIRV_MEMORY_CACHE = new ConcurrentHashMap<>();
    private static volatile Path diskCacheDir;

    private long compiler;

    public ShadercCompiler() {
        this.compiler = shaderc_compiler_initialize();
        if (this.compiler == 0L) {
            throw new IllegalStateException("Failed to initialize LWJGL Shaderc compiler");
        }
    }

    public static void setDiskCacheDir(Path dir) {
        diskCacheDir = dir;
        if (dir != null) {
            try {
                Files.createDirectories(dir);
            } catch (IOException ignored) {}
        }
    }

    public static void clearMemoryCache() {
        SPIRV_MEMORY_CACHE.clear();
    }

    /**
     * Runs Shaderc's standards-compliant GLSL preprocessor with the supplied macro definitions.
     * Used before interface extraction so disabled {@code #ifdef} branches do not emit bindings.
     */
    public synchronized String preprocess(String glslSource, Stage stage, String label, Map<String, String> macros) {
        ensureOpen();
        long options = shaderc_compile_options_initialize();
        long result = 0L;
        ByteBuffer srcBuf = null;
        ByteBuffer labelBuf = null;
        ByteBuffer entryBuf = null;
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_suppress_warnings(options);
            if (macros != null) {
                for (var e : macros.entrySet()) {
                    shaderc_compile_options_add_macro_definition(options, e.getKey(), e.getValue());
                }
            }
            // Use heap-allocated off-heap UTF-8 buffers instead of LWJGL's 64 KB MemoryStack so
            // large real-world packs (Complementary, BSL, Bliss, etc., >200 KB) never overflow.
            srcBuf = MemoryUtil.memUTF8(glslSource, false);
            labelBuf = MemoryUtil.memUTF8(label, true);
            entryBuf = MemoryUtil.memUTF8("main", true);
            result = shaderc_compile_into_preprocessed_text(
                compiler, srcBuf, stage.shadercKind, labelBuf, entryBuf, options
            );
            int status = shaderc_result_get_compilation_status(result);
            if (status != shaderc_compilation_status_success) {
                String msg = shaderc_result_get_error_message(result);
                throw new IllegalStateException("GLSL preprocess failed (" + label + "): " + msg);
            }
            ByteBuffer bytes = shaderc_result_get_bytes(result);
            if (bytes == null) return "";
            byte[] arr = new byte[bytes.remaining()];
            bytes.duplicate().get(arr);
            return new String(arr, StandardCharsets.UTF_8);
        } finally {
            if (entryBuf != null) MemoryUtil.memFree(entryBuf);
            if (labelBuf != null) MemoryUtil.memFree(labelBuf);
            if (srcBuf != null) MemoryUtil.memFree(srcBuf);
            if (result != 0L) shaderc_result_release(result);
            shaderc_compile_options_release(options);
        }
    }

    /**
     * Compiles lowered GLSL 450 source to Vulkan 1.2 SPIR-V bytecode.
     */
    public synchronized ByteBuffer compileToSpirv(String glsl450, Stage stage, String label, boolean optimize) {
        ensureOpen();
        String key = hashKey(stage, optimize, glsl450);

        byte[] cached = SPIRV_MEMORY_CACHE.get(key);
        if (cached != null) {
            return wrapDirect(cached);
        }
        byte[] disk = readDisk(key);
        if (disk != null) {
            SPIRV_MEMORY_CACHE.put(key, disk);
            return wrapDirect(disk);
        }

        long options = shaderc_compile_options_initialize();
        long result = 0L;
        ByteBuffer srcBuf = null;
        ByteBuffer labelBuf = null;
        ByteBuffer entryBuf = null;
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(
                options, optimize ? shaderc_optimization_level_performance : shaderc_optimization_level_zero
            );
            shaderc_compile_options_set_auto_bind_uniforms(options, true);
            shaderc_compile_options_set_auto_map_locations(options, true);
            shaderc_compile_options_set_suppress_warnings(options);

            srcBuf = MemoryUtil.memUTF8(glsl450, false);
            labelBuf = MemoryUtil.memUTF8(label, true);
            entryBuf = MemoryUtil.memUTF8("main", true);
            result = shaderc_compile_into_spv(compiler, srcBuf, stage.shadercKind, labelBuf, entryBuf, options);
            int status = shaderc_result_get_compilation_status(result);
            if (status != shaderc_compilation_status_success) {
                String msg = shaderc_result_get_error_message(result);
                throw new IllegalStateException("GLSL -> SPIR-V compile failed (" + label + "): " + msg);
            }
            ByteBuffer spvView = shaderc_result_get_bytes(result);
            if (spvView == null || spvView.remaining() == 0) {
                throw new IllegalStateException("Shaderc produced empty SPIR-V for " + label);
            }
            byte[] arr = new byte[spvView.remaining()];
            spvView.duplicate().get(arr);
            SPIRV_MEMORY_CACHE.put(key, arr);
            writeDisk(key, arr);
            return wrapDirect(arr);
        } finally {
            if (entryBuf != null) MemoryUtil.memFree(entryBuf);
            if (labelBuf != null) MemoryUtil.memFree(labelBuf);
            if (srcBuf != null) MemoryUtil.memFree(srcBuf);
            if (result != 0L) shaderc_result_release(result);
            shaderc_compile_options_release(options);
        }
    }

    private static ByteBuffer wrapDirect(byte[] data) {
        ByteBuffer buf = ByteBuffer.allocateDirect(data.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(data);
        buf.flip();
        return buf;
    }

    private static String hashKey(Stage stage, boolean optimize, String src) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((byte) stage.ordinal());
            md.update((byte) (optimize ? 1 : 0));
            md.update(src.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] readDisk(String key) {
        Path dir = diskCacheDir;
        if (dir == null) return null;
        Path f = dir.resolve(key + ".spv");
        if (!Files.isRegularFile(f)) return null;
        try {
            return Files.readAllBytes(f);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void writeDisk(String key, byte[] bytes) {
        Path dir = diskCacheDir;
        if (dir == null) return;
        try {
            Files.write(dir.resolve(key + ".spv"), bytes);
        } catch (IOException ignored) {}
    }

    private void ensureOpen() {
        if (compiler == 0L) {
            throw new IllegalStateException("ShadercCompiler has been closed");
        }
    }

    @Override
    public synchronized void close() {
        if (compiler != 0L) {
            shaderc_compiler_release(compiler);
            compiler = 0L;
        }
    }
}
