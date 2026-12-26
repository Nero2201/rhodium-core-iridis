package dev.iridis.shaderpack.compiler;

import dev.rhodium.backend.MetalShaderCompiler;
import dev.rhodium.nativebridge.MetalConst;
import dev.iridis.shaderpack.pack.ShaderDirectives;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.pack.ShaderProperties;
import dev.iridis.shaderpack.pack.ShaderStage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * End-to-end parallel compiler translating an entire Iris/OptiFine {@link ShaderPack} dimension
 * through {@code OptiFine GLSL → RenderPearl GLSL 450 → Vulkan SPIR-V → Apple MSL 3.1}.
 */
public final class ShaderPackCompiler {
    public record CompiledProgram(
        String name,
        ShaderStage.Phase phase,
        boolean compute,
        MetalShaderCompiler.Result vertexMsl,
        MetalShaderCompiler.Result fragmentMsl,
        MetalShaderCompiler.Result computeMsl,
        Std140Layout uniformLayout,
        List<GlslCompatibilityTransformer.SamplerBinding> samplers,
        List<GlslCompatibilityTransformer.SsboBinding> ssbos,
        int[] drawBuffers,
        ShaderDirectives directives,
        GlslCompatibilityTransformer.VertexInputMode vertexInputMode,
        int uboStageMask
    ) {}

    public record CompilationReport(
        String packName,
        String dimension,
        Map<String, CompiledProgram> programs,
        Map<String, String> failures,
        long elapsedMs,
        List<ShaderDirectives> disabledProgramDirectives
    ) {
        public CompilationReport(
            String packName,
            String dimension,
            Map<String, CompiledProgram> programs,
            Map<String, String> failures,
            long elapsedMs
        ) {
            this(packName, dimension, programs, failures, elapsedMs, List.of());
        }

        public boolean allSucceeded() {
            return failures.isEmpty();
        }
    }

    private ShaderPackCompiler() {}

    /**
     * Translates and compiles every active program of {@code pack} in {@code dimension} in parallel
     * across CPU threads, using one dedicated {@link ShadercCompiler} per worker thread.
     */
    public static CompilationReport compileDimension(
        ShaderPack pack,
        String dimension,
        Map<String, String> optionMacros,
        boolean optimizeSpirv
    ) {
        long start = System.nanoTime();
        var activeProps = pack.evaluateProperties(optionMacros);
        Map<String, ShaderPack.ProgramSources> discovered = new LinkedHashMap<>(pack.resolveDimensionPrograms(dimension, activeProps));
        // Also compile a GENERIC_GEOMETRY shadow_entities variant from shadow.vsh/fsh so entities
        // and block entities cast real-time shadows alongside GPU-indirect terrain chunks.
        if (discovered.containsKey(ShaderStage.SHADOW) && !discovered.containsKey(ShaderStage.SHADOW_ENTITIES)) {
            discovered.put(ShaderStage.SHADOW_ENTITIES, discovered.get(ShaderStage.SHADOW));
        }
        int threads = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), discovered.size()));

        Map<String, CompiledProgram> compiled = Collections.synchronizedMap(new LinkedHashMap<>());
        Map<String, String> failures = Collections.synchronizedMap(new LinkedHashMap<>());

        ThreadLocal<ShadercCompiler> threadCompiler = ThreadLocal.withInitial(ShadercCompiler::new);
        List<ShadercCompiler> created = Collections.synchronizedList(new ArrayList<>());

        Map<String, String> disabledFrags = pack.resolveDisabledFragmentSources(dimension, activeProps);
        List<ShaderDirectives> disabledDirectives = Collections.synchronizedList(new ArrayList<>());

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Void>> futures = new ArrayList<>();
            for (var entry : discovered.entrySet()) {
                String progName = entry.getKey();
                ShaderPack.ProgramSources src = entry.getValue();
                Callable<Void> task = () -> {
                    ShadercCompiler sc = threadCompiler.get();
                    if (!created.contains(sc)) created.add(sc);
                    try {
                        CompiledProgram prog = compileSingleProgram(
                            sc, progName, src, optionMacros, optimizeSpirv,
                            activeProps.separateAo(), activeProps.oldLighting(), "world-1".equals(dimension),
                            activeProps.enabledIrisFeatures(), activeProps.customImages()
                        );
                        compiled.put(progName, prog);
                    } catch (Throwable t) {
                        failures.put(progName, t.getMessage() != null ? t.getMessage() : t.toString());
                    }
                    return null;
                };
                futures.add(pool.submit(task));
            }
            for (var entry : disabledFrags.entrySet()) {
                String progName = entry.getKey();
                String fshSrc = entry.getValue();
                futures.add(pool.submit(() -> {
                    ShadercCompiler sc = threadCompiler.get();
                    if (!created.contains(sc)) created.add(sc);
                    try {
                        disabledDirectives.add(
                            GlslCompatibilityTransformer.extractDirectivesOnly(
                                sc, progName, fshSrc, optionMacros, activeProps.enabledIrisFeatures()
                            )
                        );
                    } catch (Throwable ignored) {
                        // Ignore malformed directives in disabled stages.
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                try {
                    f.get();
                } catch (Exception e) {
                    failures.put("<executor>", e.getMessage());
                }
            }
        } finally {
            for (ShadercCompiler sc : created) {
                sc.close();
            }
        }

        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        return new CompilationReport(
            pack.name(), dimension, Map.copyOf(compiled), Map.copyOf(failures), elapsedMs, List.copyOf(disabledDirectives)
        );
    }

    public static CompiledProgram compileSingleProgram(
        ShadercCompiler shaderc,
        String progName,
        ShaderPack.ProgramSources src,
        Map<String, String> optionMacros,
        boolean optimizeSpirv
    ) {
        return compileSingleProgram(shaderc, progName, src, optionMacros, optimizeSpirv, false, true, false);
    }

    public static CompiledProgram compileSingleProgram(
        ShadercCompiler shaderc,
        String progName,
        ShaderPack.ProgramSources src,
        Map<String, String> optionMacros,
        boolean optimizeSpirv,
        boolean separateAo,
        boolean oldLighting,
        boolean netherCardinal
    ) {
        return compileSingleProgram(
            shaderc, progName, src, optionMacros, optimizeSpirv,
            separateAo, oldLighting, netherCardinal, Set.of(), Map.of()
        );
    }

    public static CompiledProgram compileSingleProgram(
        ShadercCompiler shaderc,
        String progName,
        ShaderPack.ProgramSources src,
        Map<String, String> optionMacros,
        boolean optimizeSpirv,
        boolean separateAo,
        boolean oldLighting,
        boolean netherCardinal,
        Set<String> enabledIrisFeatures,
        Map<String, ShaderProperties.CustomImageDecl> customImages
    ) {
        ShaderStage.Phase phase = ShaderStage.phaseOf(progName);
        if (src.isCompute()) {
            var transformed = GlslCompatibilityTransformer.transformCompute(
                shaderc, progName, src.computeSource(), optionMacros, enabledIrisFeatures, customImages
            );
            ByteBuffer spv = shaderc.compileToSpirv(transformed.computeGlsl450(), ShadercCompiler.Stage.COMPUTE, progName + ".csh", optimizeSpirv);
            int bindings = Math.max(48, transformed.samplerBindings().size() + 4);
            MetalShaderCompiler.Result msl = MetalShaderCompiler.translate(
                spv,
                MetalShaderCompiler.Options.forShaderPack(MetalShaderCompiler.EXEC_COMPUTE, "main", bindings, false)
            );
            int uboMask = usesBuffer0(msl.mslSource()) ? MetalConst.STAGE_COMPUTE : 0;
            return new CompiledProgram(
                progName, phase, true, null, null, msl,
                transformed.uniformLayout(),
                filterLiveSamplers(transformed.samplerBindings(), null, null, msl.mslSource()),
                filterLiveSsbos(transformed.ssboBindings(), null, null, msl.mslSource()),
                transformed.drawBuffers(), transformed.directives(),
                GlslCompatibilityTransformer.VertexInputMode.GENERIC_GEOMETRY,
                uboMask
            );
        }

        GlslCompatibilityTransformer.VertexInputMode inputMode;
        if (ShaderStage.isFullscreenPass(progName) || ShaderStage.GBUFFERS_SKYBASIC.equals(progName)) {
            inputMode = GlslCompatibilityTransformer.VertexInputMode.FULLSCREEN;
        } else if (ShaderStage.isTerrainIndirectProgram(progName)) {
            inputMode = GlslCompatibilityTransformer.VertexInputMode.TERRAIN_INDIRECT;
        } else {
            inputMode = GlslCompatibilityTransformer.VertexInputMode.GENERIC_GEOMETRY;
        }
        var transformed = GlslCompatibilityTransformer.transformGraphics(
            shaderc, progName, src.vertexSource(), src.fragmentSource(), inputMode, optionMacros,
            separateAo, oldLighting, netherCardinal, enabledIrisFeatures, customImages
        );
        ByteBuffer vertSpv = shaderc.compileToSpirv(transformed.vertexGlsl450(), ShadercCompiler.Stage.VERTEX, progName + ".vsh", optimizeSpirv);
        ByteBuffer fragSpv = shaderc.compileToSpirv(transformed.fragmentGlsl450(), ShadercCompiler.Stage.FRAGMENT, progName + ".fsh", optimizeSpirv);

        int bindings = Math.max(48, transformed.samplerBindings().size() + 4);
        // Minecraft 26.4's Metal backend renders mainRenderTarget with flipY=true (OpenGL Y
        // orientation: Metal row 0 = screen bottom, row H-1 = screen top) and EndOfFrame flips
        // once on swapchain present. Keep flipY=true across EVERY shaderpack stage including FINAL
        // so all internal G-buffers, shadow maps, and the final write to mainRenderTarget match 1:1.
        boolean flipY = true;
        MetalShaderCompiler.Result vertMsl = MetalShaderCompiler.translate(
            vertSpv,
            MetalShaderCompiler.Options.forShaderPack(MetalShaderCompiler.EXEC_VERTEX, "main", bindings, flipY)
        );
        MetalShaderCompiler.Result fragMsl = MetalShaderCompiler.translate(
            fragSpv,
            MetalShaderCompiler.Options.forShaderPack(MetalShaderCompiler.EXEC_FRAGMENT, "main", bindings, false)
        );
        int uboMask = 0;
        if (usesBuffer0(vertMsl.mslSource())) uboMask |= MetalConst.STAGE_VERTEX;
        if (usesBuffer0(fragMsl.mslSource())) uboMask |= MetalConst.STAGE_FRAGMENT;
        return new CompiledProgram(
            progName, phase, false, vertMsl, fragMsl, null,
            transformed.uniformLayout(),
            filterLiveSamplers(transformed.samplerBindings(), vertMsl.mslSource(), fragMsl.mslSource(), null),
            filterLiveSsbos(transformed.ssboBindings(), vertMsl.mslSource(), fragMsl.mslSource(), null),
            transformed.drawBuffers(), transformed.directives(),
            inputMode,
            uboMask
        );
    }

    private static final Pattern LIVE_MSL_TEXTURE_BINDING = Pattern.compile("\\[\\[\\s*texture\\(\\s*(\\d+)\\s*\\)\\s*\\]\\]");
    private static final Pattern LIVE_MSL_BUFFER_BINDING = Pattern.compile("\\[\\[\\s*buffer\\(\\s*(\\d+)\\s*\\)\\s*\\]\\]");
    private static final Pattern LIVE_MSL_BUFFER0 = Pattern.compile("\\[\\[\\s*buffer\\(\\s*0\\s*\\)\\s*\\]\\]");

    private static boolean usesBuffer0(String msl) {
        return msl != null && !msl.isEmpty() && LIVE_MSL_BUFFER0.matcher(msl).find();
    }

    private static Set<Integer> collectLiveBindings(String msl, Pattern pat) {
        if (msl == null || msl.isEmpty()) return Set.of();
        Set<Integer> out = new HashSet<>();
        Matcher m = pat.matcher(msl);
        while (m.find()) {
            out.add(Integer.parseInt(m.group(1)));
        }
        return out;
    }

    /**
     * Prunes dead sampler/image declarations and computes exact per-stage Metal visibility masks
     * ({@code STAGE_VERTEX} / {@code STAGE_FRAGMENT} / {@code STAGE_COMPUTE}) by inspecting
     * surviving {@code [[texture(N)]]} bindings in the translated MSL.
     */
    private static List<GlslCompatibilityTransformer.SamplerBinding> filterLiveSamplers(
        List<GlslCompatibilityTransformer.SamplerBinding> declared,
        String vertMsl,
        String fragMsl,
        String compMsl
    ) {
        if (declared == null || declared.isEmpty()) {
            return List.of();
        }
        Set<Integer> vertBindings = collectLiveBindings(vertMsl, LIVE_MSL_TEXTURE_BINDING);
        Set<Integer> fragBindings = collectLiveBindings(fragMsl, LIVE_MSL_TEXTURE_BINDING);
        Set<Integer> compBindings = collectLiveBindings(compMsl, LIVE_MSL_TEXTURE_BINDING);
        List<GlslCompatibilityTransformer.SamplerBinding> out = new ArrayList<>(declared.size());
        for (GlslCompatibilityTransformer.SamplerBinding sb : declared) {
            int mask = 0;
            if (vertBindings.contains(sb.binding())) mask |= MetalConst.STAGE_VERTEX;
            if (fragBindings.contains(sb.binding())) mask |= MetalConst.STAGE_FRAGMENT;
            if (compBindings.contains(sb.binding())) mask |= MetalConst.STAGE_COMPUTE;
            if (mask != 0) {
                out.add(new GlslCompatibilityTransformer.SamplerBinding(
                    sb.name(), sb.glslType(), sb.binding(), mask, sb.imageFormat(), sb.memoryQualifiers()
                ));
            }
        }
        return List.copyOf(out);
    }

    private static List<GlslCompatibilityTransformer.SsboBinding> filterLiveSsbos(
        List<GlslCompatibilityTransformer.SsboBinding> declared,
        String vertMsl,
        String fragMsl,
        String compMsl
    ) {
        if (declared == null || declared.isEmpty()) {
            return List.of();
        }
        Set<Integer> vertBuffers = collectLiveBindings(vertMsl, LIVE_MSL_BUFFER_BINDING);
        Set<Integer> fragBuffers = collectLiveBindings(fragMsl, LIVE_MSL_BUFFER_BINDING);
        Set<Integer> compBuffers = collectLiveBindings(compMsl, LIVE_MSL_BUFFER_BINDING);
        List<GlslCompatibilityTransformer.SsboBinding> out = new ArrayList<>(declared.size());
        for (GlslCompatibilityTransformer.SsboBinding ssbo : declared) {
            int mask = 0;
            if (vertBuffers.contains(ssbo.metalBinding())) mask |= MetalConst.STAGE_VERTEX;
            if (fragBuffers.contains(ssbo.metalBinding())) mask |= MetalConst.STAGE_FRAGMENT;
            if (compBuffers.contains(ssbo.metalBinding())) mask |= MetalConst.STAGE_COMPUTE;
            if (mask != 0) {
                out.add(new GlslCompatibilityTransformer.SsboBinding(ssbo.irisIndex(), ssbo.metalBinding(), mask));
            }
        }
        return List.copyOf(out);
    }
}
