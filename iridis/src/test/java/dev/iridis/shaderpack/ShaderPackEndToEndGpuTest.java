package dev.iridis.shaderpack;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.rhodium.backend.MetalBackend;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalShaderCompiler;
import dev.rhodium.backend.MetalTexture;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import dev.iridis.shaderpack.compiler.GlslCompatibilityTransformer;
import dev.iridis.shaderpack.compiler.ShaderPackCompiler;
import dev.iridis.shaderpack.compiler.ShadercCompiler;
import dev.iridis.shaderpack.compiler.Std140Layout;
import dev.iridis.shaderpack.pack.BuiltInShaderPacks;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.runtime.FrameUniforms;
import dev.iridis.shaderpack.runtime.IridisShaderpackConfig;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;

/**
 * End-to-end verification of the Iridis Iris/OptiFine shaderpack pipeline:
 * ZIP pack loading → #include expansion → OptiFine GLSL compatibility lowering → Shaderc SPIR-V →
 * SPIRV-Cross MSL 3.1 (including >16 sampler constexpr folding) → real Apple Silicon Metal GPU
 * compilation and multi-pass execution with pixel readback.
 */
class ShaderPackEndToEndGpuTest {

    @Test
    void zipIrisShaderpackCompilesAndExecutesOnAppleSiliconMetal(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        Path zipPath = tempDir.resolve("IridisReferencePack.zip");
        writeSampleIrisPackZip(zipPath);

        // 1. Load ZIP shaderpack and verify properties, options, and includes
        ShaderPack pack = ShaderPack.load(zipPath);
        assertEquals("IridisReferencePack.zip", pack.name());
        assertTrue(pack.properties().profiles().containsKey("HIGH"));
        assertEquals(10008, pack.properties().blockId("minecraft:water", -1));
        assertTrue(pack.options().containsKey("BLOOM_ENABLED"));
        assertTrue(pack.options().containsKey("EXPOSURE_BOOST"));

        // 2. Compile full dimension (gbuffers_terrain, composite, composite1.csh, final) -> SPIR-V -> MSL 3.1
        var report = ShaderPackCompiler.compileDimension(pack, "world0", Map.of("BLOOM_ENABLED", "1"), true);
        assertTrue(report.allSucceeded(), "Unexpected shader compile failures: " + report.failures());
        assertTrue(report.programs().containsKey("gbuffers_terrain"));
        assertTrue(report.programs().containsKey("composite"));
        assertTrue(report.programs().containsKey("composite1"));
        assertTrue(report.programs().containsKey("final"));

        var compositeProg = report.programs().get("composite");
        assertArrayEquals(new int[] { 0, 1 }, compositeProg.drawBuffers(), "Conditional DRAWBUFFERS:01 should survive preprocessing");
        assertEquals(2048, compositeProg.directives().shadowMapResolution());
        assertEquals(-40.0f, compositeProg.directives().sunPathRotation(), 0.01f);
        assertEquals(MetalConst.FMT_RGBA16_FLOAT, compositeProg.directives().bufferFormats().get(0));
        assertTrue(compositeProg.fragmentMsl().mslSource().contains("fragment "));

        // 3. Compile ALL generated MSL programs on the REAL Apple Silicon Metal GPU and run the post-chain!
        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of("BLOOM_ENABLED", "1"), 64, 64)) {

            assertEquals(-40.0f, pipeline.sunPathRotation(), 0.01f);
            assertEquals(2, pipeline.fullscreenPassCount(), "Expected composite + final fullscreen passes");
            assertEquals(1, pipeline.computePassCount(), "Expected composite1 compute pass");

            // Also verify gbuffers_terrain MSL compiles cleanly on Apple Metal driver.
            var terrain = report.programs().get("gbuffers_terrain");
            long tvLib = MetalNative.libraryCreate(device.context(), terrain.vertexMsl().mslSource(), MetalConst.MATH_RELAXED);
            long tfLib = MetalNative.libraryCreate(device.context(), terrain.fragmentMsl().mslSource(), MetalConst.MATH_RELAXED);
            assertNotEquals(0L, tvLib);
            assertNotEquals(0L, tfLib);
            MetalNative.release(tvLib);
            MetalNative.release(tfLib);

            // Seed colortex0 with a known color and execute composite -> final -> outputTarget!
            MetalTexture output = device.createExtendedTexture(
                "pack_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 64, 64, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalBuffer readback = (MetalBuffer) device.createBuffer(() -> "pack_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 64L * 64L * 4L);

            pipeline.uniforms().beginFrame(64, 64);
            pipeline.uniforms().rainStrength = 0.0f;
            pipeline.targets().resetFlipsForFrame();
            // Clear colortex0 to (0.2, 0.4, 0.6, 1.0)
            MetalTexture c0 = pipeline.targets().readColorTarget(0);
            MetalNative.clearTexture(device.encoder().frame(), c0.handle(), 0, 0, 0.2f, 0.4f, 0.6f, 1.0f, 0.0, false);

            pipeline.executePostChain(output);
            assertFalse(pipeline.hasFailed(), "ShaderPackPipeline execution should succeed cleanly");

            device.encoder().copyTextureToBuffer(output, readback, 0L, 0, 0, 0, 64, 64);
            device.encoder().waitForGpuIdle();

            // composite boosts color by EXPOSURE_BOOST (1.5x -> ~0.3, 0.6, 0.9), final applies tint/clamping!
            long addr = readback.contentsAddress() + (32 * 64 + 32) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + 1));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + 2));
            assertTrue(r > 60 && r < 95, "Expected boosted red near 76, got " + r);
            assertTrue(g > 130 && g < 175, "Expected boosted green near 153, got " + g);
            assertTrue(b > 200, "Expected boosted blue near 230, got " + b);

            readback.close();
            output.close();
        }
    }

    @Test
    void over16SamplersFoldToConstexprAndCompileOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        // Build a fragment shader referencing 20 distinct samplers (exceeds Metal's 16-sampler state limit!)
        StringBuilder fsh = new StringBuilder("#version 120\nvarying vec2 texcoord;\n");
        for (int i = 0; i < 20; i++) {
            fsh.append("uniform sampler2D tex").append(i).append(";\n");
        }
        fsh.append("void main() {\n  vec4 sum = vec4(0.0);\n");
        for (int i = 0; i < 20; i++) {
            fsh.append("  sum += texture2D(tex").append(i).append(", texcoord);\n");
        }
        fsh.append("  gl_FragData[0] = sum / 20.0;\n}\n");

        String vsh = """
            #version 120
            varying vec2 texcoord;
            void main() {
                texcoord = gl_MultiTexCoord0.st;
                gl_Position = ftransform();
            }
            """;

        try (ShadercCompiler sc = new ShadercCompiler()) {
            var transformed = GlslCompatibilityTransformer.transformGraphics(sc, "many_samplers", vsh, fsh.toString(), true, Map.of());
            ByteBuffer spv = sc.compileToSpirv(transformed.fragmentGlsl450(), ShadercCompiler.Stage.FRAGMENT, "many_samplers.fsh", true);
            MetalShaderCompiler.Result msl = MetalShaderCompiler.translate(
                spv, MetalShaderCompiler.Options.forShaderPack(MetalShaderCompiler.EXEC_FRAGMENT, "main", 24, false)
            );
            assertEquals(20, msl.samplerCount());
            assertTrue(msl.constexprSamplersFolded() >= 4, "Overflow samplers beyond Metal's 16-sampler limit should fold to constexpr samplers");
            assertTrue(msl.mslSource().contains("constexpr sampler"), "Generated MSL should contain constexpr sampler");

            // Prove Apple's Metal compiler accepts the generated 20-sampler MSL without exceeding limits!
            MetalNative.load();
            long ctx = MetalNative.contextCreate();
            try {
                long lib = MetalNative.libraryCreate(ctx, msl.mslSource(), MetalConst.MATH_RELAXED);
                assertNotEquals(0L, lib);
                MetalNative.release(lib);
            } finally {
                MetalNative.contextDestroy(ctx);
            }
        }
    }

    @Test
    void std140UniformPackingMatchesGlslRules() {
        Std140Layout layout = Std140Layout.compute(List.of(
            new Std140Layout.UniformDecl("viewWidth", "float", 0),
            new Std140Layout.UniformDecl("viewHeight", "float", 0),
            new Std140Layout.UniformDecl("cameraPosition", "vec3", 0),
            new Std140Layout.UniformDecl("gbufferModelView", "mat4", 0),
            new Std140Layout.UniformDecl("frameCounter", "int", 0)
        ));
        assertEquals(0, layout.field("viewWidth").byteOffset());
        assertEquals(4, layout.field("viewHeight").byteOffset());
        assertEquals(16, layout.field("cameraPosition").byteOffset()); // vec3 aligns to 16 in std140
        assertEquals(32, layout.field("gbufferModelView").byteOffset());
        assertEquals(96, layout.field("frameCounter").byteOffset());

        FrameUniforms u = new FrameUniforms();
        u.viewWidth = 2560;
        u.viewHeight = 1440;
        u.cameraPosition.set(10.5f, 70.0f, -42.25f);
        u.frameCounter = 123;

        ByteBuffer buf = ByteBuffer.allocateDirect(layout.totalBytes()).order(ByteOrder.LITTLE_ENDIAN);
        u.packInto(layout, buf);
        assertEquals(2560.0f, buf.getFloat(0), 0.001f);
        assertEquals(1440.0f, buf.getFloat(4), 0.001f);
        assertEquals(10.5f, buf.getFloat(16), 0.001f);
        assertEquals(70.0f, buf.getFloat(20), 0.001f);
        assertEquals(-42.25f, buf.getFloat(24), 0.001f);
        assertEquals(123, buf.getInt(96));
    }

    @Test
    void builtInEnhancedPackExecutesWorldPostChainAndMetalFxUnderValidation(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        ShaderPack enhanced = BuiltInShaderPacks.createEnhancedPack();
        assertTrue(enhanced.options().containsKey("BLOOM_STRENGTH"));
        assertTrue(enhanced.options().containsKey("ACES_TONEMAP"));
        assertTrue(enhanced.options().containsKey("ATMOSPHERIC_FOG"));
        assertTrue(enhanced.properties().profiles().containsKey("HIGH"));

        // Verify Iris-compatible per-pack option file persistence roundtrip.
        IridisShaderpackConfig.savePackOptionOverrides(tempDir, enhanced.name(), Map.of("BLOOM_STRENGTH", "0.40", "VIGNETTE", "false"));
        Map<String, String> loaded = IridisShaderpackConfig.loadPackOptionOverrides(tempDir, enhanced.name());
        assertEquals("0.40", loaded.get("BLOOM_STRENGTH"));
        assertEquals("false", loaded.get("VIGNETTE"));

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, enhanced, "world0", loaded, 128, 128)) {

            assertTrue(pipeline.compilationReport().allSucceeded(),
                "Built-in enhanced pack should compile with 0 errors: " + pipeline.compilationReport().failures());
            assertEquals(3, pipeline.fullscreenPassCount(), "Expected composite + composite1 + final");

            MetalTexture sceneColor = device.createExtendedTexture(
                "world_color", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 128, 128, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_STORAGE
            );
            MetalTexture sceneDepth = device.createExtendedTexture(
                "world_depth", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, 128, 128, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "enhanced_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 128L * 128L * 4L);

            // Seed distinct top (OpenGL y=120: sky blue) vs bottom (OpenGL y=8: green terrain) so we
            // also assert that post-only packs preserve mainRenderTarget's OpenGL Y orientation!
            MetalNative.clearTexture(device.encoder().frame(), sceneColor.handle(), 0, 0, 0.25f, 0.72f, 0.22f, 1.0f, 0.0, false);
            MetalNative.clearRegion(device.encoder().frame(), sceneColor.handle(), 0L, 0, 0, 64, 128, 64, 0.20f, 0.45f, 0.92f, 1.0f, 0.0f);
            MetalNative.clearTexture(device.encoder().frame(), sceneDepth.handle(), 0, 0, 0f, 0f, 0f, 0f, 0.08, true);

            pipeline.beginFrame(128, 128);
            pipeline.uniforms().projection.identity().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f, false);
            pipeline.uniforms().modelView.identity();
            pipeline.uniforms().setCameraPosition(12.5, 72.25, -8.75);
            pipeline.uniforms().updateCelestialVectorsAndShadowMatrices(0.12f, -30.0f, 128.0f);
            pipeline.uniforms().updateSmoothedValues();

            // Run full world post-chain WITH MC 26.4 reversed-Z depth conversion + MetalFX Spatial 75% upscale!
            pipeline.executeWorldPostChain(sceneColor, sceneDepth, true, 0.75f, true);
            assertFalse(pipeline.hasFailed(), "Built-in enhanced world post-chain + MetalFX should succeed cleanly");

            device.encoder().copyTextureToBuffer(sceneColor, rb, 0L, 0, 0, 0, 128, 128);
            device.encoder().waitForGpuIdle();

            long botPx = rb.contentsAddress() + (20L * 128L + 64L) * 4L;
            int botR = Byte.toUnsignedInt(MemoryUtil.memGetByte(botPx));
            int botG = Byte.toUnsignedInt(MemoryUtil.memGetByte(botPx + 1));
            int botB = Byte.toUnsignedInt(MemoryUtil.memGetByte(botPx + 2));
            assertTrue(botG > botB + 20 && botG > 60,
                "Expected green ground preserved at bottom (y=20), got (" + botR + "," + botG + "," + botB + ")");

            long topPx = rb.contentsAddress() + (108L * 128L + 64L) * 4L;
            int topR = Byte.toUnsignedInt(MemoryUtil.memGetByte(topPx));
            int topG = Byte.toUnsignedInt(MemoryUtil.memGetByte(topPx + 1));
            int topB = Byte.toUnsignedInt(MemoryUtil.memGetByte(topPx + 2));
            assertTrue(topB > topR + 30 && topB > 80,
                "Expected blue sky preserved at top (y=108, no Y-flip), got (" + topR + "," + topG + "," + topB + ")");

            rb.close();
            sceneDepth.close();
            sceneColor.close();
        }
    }

    @Test
    void modernGlsl330MultiOutAndCustomPngTextureCompileAndRunOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        // Create a tiny 4x4 bright-green PNG custom texture inside the pack
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                img.setRGB(x, y, 0xFF20FF40);
            }
        }
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);

        Map<String, String> text = new LinkedHashMap<>();
        text.put("shaders/shaders.properties", """
            texture.composite.customTint = textures/tint.png
            format.colortex0 = RGBA16F
            """);
        text.put("shaders/composite.vsh", """
            #version 330 core
            out vec2 uv;
            void main() {
                gl_Position = ftransform();
                gl_TexCoord[0] = gl_MultiTexCoord0;
                uv = gl_MultiTexCoord0.xy;
            }
            """);
        text.put("shaders/composite.fsh", """
            #version 330 core
            uniform sampler2D colortex0;
            uniform sampler2D customTint;
            uniform sampler2D noisetex;
            uniform sampler2D shadowtex0;
            in vec2 uv;
            out vec4 outColor;
            out vec4 outAux;
            /* RENDERTARGETS: 0,1 */
            void main() {
                vec3 base = texture(colortex0, gl_TexCoord[0].xy).rgb;
                vec3 tint = texture(customTint, uv).rgb;
                float n = texture(noisetex, uv).r * 0.01;
                float sh = shadow2DProj(shadowtex0, vec4(uv, 0.5, 1.0)).r;
                outColor = vec4(base * tint * max(sh, 0.5) + n, 1.0);
                outAux = vec4(tint, 1.0);
            }
            """);
        text.put("shaders/final.vsh", """
            #version 330 core
            out vec2 uv;
            void main() {
                gl_Position = ftransform();
                uv = gl_MultiTexCoord0.xy;
            }
            """);
        text.put("shaders/final.fsh", """
            #version 330 core
            uniform sampler2D colortex0;
            in vec2 uv;
            out vec4 fragColor;
            void main() {
                fragColor = vec4(texture(colortex0, uv).rgb, 1.0);
            }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles(
            "Modern330Pack", null, text, Map.of("shaders/textures/tint.png", pngOut.toByteArray())
        );

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 32, 32)) {
            assertTrue(pipeline.compilationReport().allSucceeded(),
                "Modern GLSL 330 pack failures: " + pipeline.compilationReport().failures());
            assertNotNull(pipeline.targets().customTexture("customTint"), "Custom PNG texture should be uploaded");

            MetalTexture color = device.createExtendedTexture(
                "m330_color", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 32, 32, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "m330_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 32L * 32L * 4L);
            MetalNative.clearTexture(device.encoder().frame(), color.handle(), 0, 0, 1.0f, 1.0f, 1.0f, 1.0f, 0.0, false);

            pipeline.beginFrame(32, 32);
            pipeline.executeWorldPostChain(color, null, false, 1.0f);
            assertFalse(pipeline.hasFailed());

            device.encoder().copyTextureToBuffer(color, rb, 0L, 0, 0, 0, 32, 32);
            device.encoder().waitForGpuIdle();

            long p = rb.contentsAddress() + (16L * 32L + 16L) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(p));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(p + 1));
            assertTrue(g > 200 && r < 60, "Expected green custom PNG tint applied, got r=" + r + ", g=" + g);

            rb.close();
            color.close();
        }
    }

    @Test
    void largeRealWorldIrisPatternsCompileOptimizedWithoutCollisions() {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        // Build >80 KB shader source (exceeds LWJGL's 64 KB default MemoryStack) with real-world
        // Iris patterns: multi-variable flat/noperspective varyings, mat3 varying span,
        // MC_RENDER_STAGE_* macros, gl_VertexID, implicit projectionMatrix/modelViewMatrix,
        // writeonly-before-uniform compute images, and conditional #if in shaders.properties.
        StringBuilder padding = new StringBuilder(90_000);
        for (int i = 0; i < 1200; i++) {
            padding.append("// padding line to exceed 64KB LWJGL MemoryStack buffer safely: idx=").append(i).append('\n');
        }

        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/shaders.properties", """
            #define FEATURE_LEVEL 2
            #if FEATURE_LEVEL == 0
                program.world0/composite.enabled = false
            #endif
            #if FEATURE_LEVEL > 0 && !defined(DISABLE_SHADOW)
                program.world0/shadow.enabled = true
            #else
                program.world0/shadow.enabled = false
            #endif
            #if DISABLED_COMPUTE == 0
                program.world0/shadowcomp.enabled = false
            #endif
            """);
        files.put("shaders/world0/composite.vsh", """
            #version 330 compatibility
            #define DISABLED_COMPUTE 0
            """ + padding + """
            noperspective out vec2 texCoord;
            flat out vec3 upVec, sunVec, eastVec;
            out mat3 basisMat;
            flat out float scalarFlag;
            void main() {
                gl_Position = ftransform();
                texCoord = gl_MultiTexCoord0.xy;
                upVec = vec3(0.0, 1.0, 0.0);
                sunVec = vec3(0.5, 0.8, 0.1);
                eastVec = vec3(1.0, 0.0, 0.0);
                basisMat = mat3(1.0);
                scalarFlag = float(gl_VertexID % 6);
            }
            """);
        files.put("shaders/world0/composite.fsh", """
            #version 330 compatibility
            uniform sampler2D colortex0;
            noperspective in vec2 texCoord;
            flat in vec3 upVec, sunVec, eastVec;
            in mat3 basisMat;
            flat in float scalarFlag;
            /* DRAWBUFFERS:0 */
            void main() {
                vec3 c = texture(colortex0, texCoord).rgb;
                vec3 n = basisMat * normalize(upVec + sunVec + eastVec);
                gl_FragData[0] = vec4(c * (0.8 + 0.1 * n.y + 0.0 * scalarFlag), 1.0);
            }
            """);
        files.put("shaders/world0/gbuffers_skytextured.vsh", """
            #version 330 compatibility
            out vec2 uv;
            void main() {
                gl_Position = projectionMatrix * (modelViewMatrix * gl_Vertex);
                uv = gl_MultiTexCoord0.xy;
            }
            """);
        files.put("shaders/world0/gbuffers_skytextured.fsh", """
            #version 330 compatibility
            uniform int renderStage;
            in vec2 uv;
            /* DRAWBUFFERS:0 */
            void main() {
                float boost = (renderStage == MC_RENDER_STAGE_SUN || renderStage == MC_RENDER_STAGE_MOON
                    || renderStage == MC_RENDER_STAGE_STARS) ? 1.5 : 1.0;
                gl_FragData[0] = vec4(uv, boost, 1.0);
            }
            """);
        files.put("shaders/world0/shadowcomp.csh", """
            #version 430 core
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
            writeonly uniform image2D outImg;
            void main() {
                imageStore(outImg, ivec2(gl_GlobalInvocationID.xy), vec4(1.0));
            }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles("LargeIrisPatternsPack", null, files);
        ShaderPackCompiler.CompilationReport rep = ShaderPackCompiler.compileDimension(pack, "world0", Map.of(), true);
        assertTrue(rep.allSucceeded(), "All enabled stages should compile with SPIR-V optimization: " + rep.failures());
        assertTrue(rep.programs().containsKey("composite"), "composite should be enabled by #if FEATURE_LEVEL != 0");
        assertTrue(rep.programs().containsKey("gbuffers_skytextured"), "gbuffers_skytextured should compile");
        assertFalse(rep.programs().containsKey("shadowcomp"), "shadowcomp should be disabled by #if DISABLED_COMPUTE == 0");

        // Re-enable shadowcomp with an override to verify writeonly-before-uniform image2D compiles too.
        ShaderPackCompiler.CompilationReport repWithComp = ShaderPackCompiler.compileDimension(
            pack, "world0", Map.of("DISABLED_COMPUTE", "1"), true
        );
        assertTrue(repWithComp.allSucceeded(), "Compute image2D stage should compile cleanly: " + repWithComp.failures());
        assertTrue(repWithComp.programs().containsKey("shadowcomp"), "shadowcomp should compile when enabled");
    }

    @Test
    void shadowMapAndGbuffersTerrainWaterMrtExecuteUnderValidation() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/block.properties", """
            #if MC_VERSION >= 11300
            block.32000 = water
            block.10009 = oak_leaves:waterlogged=false
            #endif
            """);
        files.put("shaders/gbuffers_skybasic.vsh", """
            #version 120
            void main() { gl_Position = ftransform(); }
            """);
        files.put("shaders/gbuffers_skybasic.fsh", """
            #version 120
            uniform vec3 skyColor;
            /* DRAWBUFFERS:0 */
            void main() { gl_FragData[0] = vec4(skyColor, 1.0); }
            """);
        files.put("shaders/shadow.vsh", """
            #version 120
            attribute vec4 mc_Entity;
            varying vec2 uv;
            void main() {
                gl_Position = ftransform();
                uv = gl_MultiTexCoord0.xy;
            }
            """);
        files.put("shaders/shadow.fsh", """
            #version 120
            uniform sampler2D tex;
            varying vec2 uv;
            /* DRAWBUFFERS:0 */
            void main() {
                gl_FragData[0] = texture2D(tex, uv);
            }
            """);
        files.put("shaders/gbuffers_terrain.vsh", """
            #version 120
            attribute vec4 mc_Entity;
            attribute vec4 at_tangent;
            attribute vec4 mc_midTexCoord;
            varying vec2 uv;
            varying vec3 nrm;
            varying vec4 shadowPos;
            uniform mat4 shadowProjection;
            uniform mat4 shadowModelView;
            void main() {
                gl_Position = ftransform();
                uv = gl_MultiTexCoord0.xy;
                nrm = normalize(gl_NormalMatrix * gl_Normal);
                shadowPos = shadowProjection * shadowModelView * gl_Vertex;
            }
            """);
        files.put("shaders/gbuffers_terrain.fsh", """
            #version 120
            uniform sampler2D tex;
            uniform sampler2DShadow shadowtex0;
            varying vec2 uv;
            varying vec3 nrm;
            varying vec4 shadowPos;
            /* DRAWBUFFERS:01 */
            void main() {
                vec3 sp = (shadowPos.xyz / max(abs(shadowPos.w), 0.0001)) * 0.5 + 0.5;
                float lit = shadow2D(shadowtex0, vec3(sp.xy, sp.z - 0.002)).r;
                vec3 albedo = texture2D(tex, uv).rgb * (0.35 + 0.65 * lit);
                gl_FragData[0] = vec4(albedo, 1.0);
                gl_FragData[1] = vec4(nrm * 0.5 + 0.5, 1.0);
            }
            """);
        files.put("shaders/gbuffers_water.vsh", """
            #version 120
            attribute vec4 mc_Entity;
            varying float isWater;
            void main() {
                gl_Position = ftransform();
                isWater = (abs(mc_Entity.x - 32000.0) < 0.5) ? 1.0 : 0.0;
            }
            """);
        files.put("shaders/gbuffers_water.fsh", """
            #version 120
            uniform sampler2D colortex0;
            uniform sampler2D depthtex1;
            varying float isWater;
            /* DRAWBUFFERS:0 */
            void main() {
                vec3 waterCol = mix(vec3(0.7, 0.7, 0.7), vec3(0.15, 0.45, 0.92), isWater);
                gl_FragData[0] = vec4(waterCol, 0.85);
            }
            """);
        files.put("shaders/final.vsh", """
            #version 120
            varying vec2 texcoord;
            void main() {
                gl_Position = ftransform();
                texcoord = gl_MultiTexCoord0.xy;
            }
            """);
        files.put("shaders/final.fsh", """
            #version 120
            uniform sampler2D colortex0;
            varying vec2 texcoord;
            void main() {
                gl_FragColor = vec4(texture2D(colortex0, texcoord).rgb, 1.0);
            }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles("Phase3MrtShadowPack", null, files);
        assertEquals(32000, pack.properties().resolveBlockId("minecraft:water", Map.of(), 0));
        assertEquals(10009, pack.properties().resolveBlockId("minecraft:oak_leaves", Map.of("waterlogged", "false"), 0));

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 128, 128)) {

            assertTrue(pipeline.compilationReport().allSucceeded(),
                "Phase 3 shadow+gbuffers pack must compile cleanly: " + pipeline.compilationReport().failures());
            assertTrue(pipeline.hasShadowPass());
            assertTrue(pipeline.hasTerrainPasses());

            MetalBuffer chunkInfos = (MetalBuffer) device.createBuffer(() -> "ci", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE, 256);
            ByteBuffer ci = MemoryUtil.memByteBuffer(chunkInfos.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
            ci.putInt(0, 0); ci.putInt(4, 70); ci.putInt(8, 0);
            ci.putFloat(12, 1.0f); ci.putInt(16, 0); ci.putInt(20, 2);

            MetalBuffer idxBuf = (MetalBuffer) device.createBuffer(() -> "idx", GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_MAP_WRITE, 256);
            ByteBuffer ib = MemoryUtil.memByteBuffer(idxBuf.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
            ib.putShort(0, (short) 0); ib.putShort(2, (short) 1); ib.putShort(4, (short) 2);
            ib.putShort(6, (short) 2); ib.putShort(8, (short) 3); ib.putShort(10, (short) 0);

            MetalBuffer cmdBuf = (MetalBuffer) device.createBuffer(() -> "cmd", GpuBuffer.USAGE_MAP_WRITE, 256);
            ByteBuffer cb = MemoryUtil.memByteBuffer(cmdBuf.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
            cb.putInt(0, 6); cb.putInt(4, 1); cb.putInt(8, 0); cb.putInt(12, 0); cb.putInt(16, 0);

            MetalBuffer solidTvb = buildSingleTerrainQuadBuffer(device, -2.0f, 12.0f, 0);
            MetalBuffer waterTvb = buildSingleTerrainQuadBuffer(device, -1.0f, 6.0f, 32000);
            var terrain = new dev.iridis.shaderpack.runtime.TerrainDrawFrame(
                chunkInfos, 0L,
                List.of(new dev.iridis.shaderpack.runtime.TerrainDrawFrame.Batch(solidTvb, 0, 160, idxBuf, 0, MetalConst.INDEX_UINT16, cmdBuf, 0, 1)),
                List.of(),
                List.of(new dev.iridis.shaderpack.runtime.TerrainDrawFrame.Batch(waterTvb, 0, 160, idxBuf, 0, MetalConst.INDEX_UINT16, cmdBuf, 0, 1)),
                pipeline.targets().defaultWhiteTex().handle(),
                pipeline.targets().defaultWhiteTex().handle(),
                2048, 2048
            );

            MetalTexture sceneColor = device.createExtendedTexture("p3_sc", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 128, 128, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_STORAGE);
            MetalTexture sceneDepth = device.createExtendedTexture("p3_sd", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, 128, 128, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE);
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "p3_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 128L * 128L * 4L);

            MetalNative.clearTexture(device.encoder().frame(), sceneColor.handle(), 0, 0, 0f, 0f, 0f, 1f, 0.0, false);
            MetalNative.clearTexture(device.encoder().frame(), sceneDepth.handle(), 0, 0, 0f, 0f, 0f, 0f, 0.0, true);

            pipeline.beginFrame(128, 128);
            pipeline.uniforms().projection.identity().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f, false);
            pipeline.uniforms().modelView.identity().rotateX((float) Math.toRadians(20.0));
            pipeline.uniforms().setCameraPosition(0.0, 72.0, 0.0);
            pipeline.uniforms().skyColor.set(0.35f, 0.65f, 0.98f);
            pipeline.uniforms().updateCelestialVectorsAndShadowMatrices(0.08f, -30.0f, 128.0f);
            pipeline.uniforms().updateSmoothedValues();

            pipeline.executeWorldFrame(sceneColor, sceneDepth, terrain, false, 1.0f, true);
            assertFalse(pipeline.hasFailed(), "Phase 3 Shadow + MRT GBuffer + Water frame must succeed");

            device.encoder().copyTextureToBuffer(sceneColor, rb, 0L, 0, 0, 0, 128, 128);
            device.encoder().waitForGpuIdle();

            // MC 26.4 mainRenderTarget uses OpenGL Y orientation (row 0 = screen bottom, row H-1 = screen top).
            // So procedural sky (gbuffers_skybasic) must land at y=118 (top) and water (mc_Entity=32000) at y=18 (bottom)!
            long skyPx = rb.contentsAddress() + (118L * 128L + 64L) * 4L;
            int skyB = Byte.toUnsignedInt(MemoryUtil.memGetByte(skyPx + 2));
            long waterPx = rb.contentsAddress() + (18L * 128L + 64L) * 4L;
            int watR = Byte.toUnsignedInt(MemoryUtil.memGetByte(waterPx));
            int watB = Byte.toUnsignedInt(MemoryUtil.memGetByte(waterPx + 2));
            assertTrue(skyB > 200, "Expected procedural gbuffers_skybasic blue at OpenGL top (y=118), got B=" + skyB);
            assertTrue(watB > watR + 60, "Expected mc_Entity=32000 water shader blue at OpenGL bottom (y=18), got R=" + watR + " B=" + watB);

            rb.close(); sceneDepth.close(); sceneColor.close();
            solidTvb.close(); waterTvb.close(); cmdBuf.close(); idxBuf.close(); chunkInfos.close();
        }
    }

    private static MetalBuffer buildSingleTerrainQuadBuffer(MetalDevice dev, float y, float halfSize, int blockId) {
        MetalBuffer buf = (MetalBuffer) dev.createBuffer(() -> "p3_tvb", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, 256);
        ByteBuffer b = MemoryUtil.memByteBuffer(buf.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 256; i += 4) b.putInt(i, 0);
        b.putInt(0, (7 << 16) | (7 << 8) | 7);
        b.putInt(4, 0xFFFFFF00);
        b.putInt(8, 0xFFFFFFFF);
        b.putInt(12, 0xF000F000);
        b.putInt(16, 0xF000F000);
        b.putInt(20, 0);
        b.putInt(24, blockId);
        b.putInt(28, 0);
        float[][] corners = {
            { -halfSize, y, -halfSize, 0f, 0f },
            { -halfSize, y,  halfSize, 0f, 1f },
            {  halfSize, y,  halfSize, 1f, 1f },
            {  halfSize, y, -halfSize, 1f, 0f }
        };
        for (int c = 0; c < 4; c++) {
            int off = 32 + c * 32;
            b.putFloat(off + 0, corners[c][0]);
            b.putFloat(off + 4, corners[c][1]);
            b.putFloat(off + 8, corners[c][2]);
            b.putFloat(off + 12, corners[c][3]);
            b.putFloat(off + 16, corners[c][4]);
        }
        return buf;
    }

    @Test
    void commentWrappedFormatsStageCustomTexturesAndPrioritySamplersRunOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                img.setRGB(x, y, 0xFF3399FF); // Distinct blue-cyan custom cloud-water PNG (B=255)
            }
        }
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);

        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/shaders.properties", """
            texture.noise = lib/noise.png
            texture.deferred.colortex3 = lib/cloud_water.png
            texture.gbuffers.gaux4 = lib/cloud_water.png
            """);
        files.put("shaders/deferred.vsh", """
            #version 120
            varying vec2 uv;
            void main() {
                gl_Position = ftransform();
                uv = gl_MultiTexCoord0.xy;
            }
            """);
        files.put("shaders/deferred.fsh", """
            #version 120
            /*
            const int colortex0Format = R11F_G11F_B10F;
            const int colortex4Format = RGBA8_SNORM;
            */
            uniform sampler2D colortex0, colortex1, colortex2, colortex4, colortex5, colortex6, colortex7;
            uniform sampler2D colortex8, colortex9, colortex10, colortex11, colortex12, colortex13, colortex14, colortex15;
            uniform sampler2D colortex3;
            uniform sampler2D noisetex;
            uniform sampler2D depthtex1;
            uniform sampler2D tex;
            uniform float cloudHeight;
            varying vec2 uv;
            /* DRAWBUFFERS:04 */
            void main() {
                float cloud = texture2D(colortex3, uv * 4.0).b;
                float n = texture2D(noisetex, uv * 2.0).b;
                float d = texture2D(depthtex1, uv).r;
                float hOk = cloudHeight > 100.0 ? 1.0 : 0.0;
                gl_FragData[0] = vec4(0.1 * n, 0.2 * d, cloud * hOk, 1.0);
                gl_FragData[1] = vec4(-0.5, 0.5, -0.25, 1.0);
            }
            """);
        files.put("shaders/final.vsh", """
            #version 120
            varying vec2 uv;
            void main() {
                gl_Position = ftransform();
                uv = gl_MultiTexCoord0.xy;
            }
            """);
        files.put("shaders/final.fsh", """
            #version 120
            uniform sampler2D colortex0;
            uniform sampler2D colortex4;
            varying vec2 uv;
            void main() {
                vec3 c = texture2D(colortex0, uv).rgb;
                vec3 n = texture2D(colortex4, uv).rgb;
                // Negative SNORM normal (-0.5) must survive round-trip instead of clamping to 0!
                float snormOk = (n.x < -0.3 && n.z < -0.1) ? 1.0 : 0.0;
                gl_FragColor = vec4(snormOk, c.g, c.b, 1.0);
            }
            """);

        byte[] pngBytes = pngOut.toByteArray();
        ShaderPack pack = ShaderPack.fromInMemoryFiles(
            "CommentDirectiveAndCustomTexPack", null, files,
            Map.of("shaders/lib/cloud_water.png", pngBytes, "shaders/lib/noise.png", pngBytes)
        );

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 64, 64)) {
            assertTrue(pipeline.compilationReport().allSucceeded(),
                "Unexpected failures: " + pipeline.compilationReport().failures());
            assertEquals(MetalConst.FMT_RG11B10_FLOAT, pipeline.targets().formatOf(0),
                "Comment-wrapped colortex0Format = R11F_G11F_B10F must be parsed");
            assertEquals(MetalConst.FMT_RGBA8_SNORM, pipeline.targets().formatOf(4),
                "Comment-wrapped colortex4Format = RGBA8_SNORM must be parsed");
            assertNotNull(pipeline.targets().stageCustomTexture(dev.iridis.shaderpack.pack.ShaderStage.Phase.DEFERRED, "colortex3"));
            assertNotNull(pipeline.targets().stageCustomTexture(dev.iridis.shaderpack.pack.ShaderStage.Phase.GBUFFERS, "gaux4"));
            assertNotNull(pipeline.targets().stageCustomTexture(dev.iridis.shaderpack.pack.ShaderStage.Phase.GBUFFERS, "colortex7"));
            assertNotNull(pipeline.targets().stageCustomTexture(dev.iridis.shaderpack.pack.ShaderStage.Phase.SHADOW, "gaux4"));
            assertNull(pipeline.targets().stageCustomTexture(dev.iridis.shaderpack.pack.ShaderStage.Phase.COMPOSITE, "colortex3"));

            var defProg = pipeline.compilationReport().programs().get("deferred");
            for (var sb : defProg.samplers()) {
                if (sb.name().equals("colortex3") || sb.name().equals("noisetex")
                    || sb.name().equals("depthtex1") || sb.name().equals("tex")) {
                    assertTrue(sb.binding() < MetalConst.MAX_SAMPLERS,
                        "Priority sampler '" + sb.name() + "' must be < 16, got " + sb.binding());
                }
            }

            // Use standard RenderPearl createTexture() to also verify MetalDevice grants storage usage for hardware MetalFX!
            MetalTexture sceneColor = (MetalTexture) device.createTexture(
                "rp_main_color",
                com.mojang.renderpearl.api.textures.GpuTexture.USAGE_RENDER_ATTACHMENT
                    | com.mojang.renderpearl.api.textures.GpuTexture.USAGE_TEXTURE_BINDING
                    | com.mojang.renderpearl.api.textures.GpuTexture.USAGE_COPY_SRC
                    | com.mojang.renderpearl.api.textures.GpuTexture.USAGE_COPY_DST,
                GpuFormat.RGBA8_UNORM, 64, 64, 1, 1
            );
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "snorm_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 64L * 64L * 4L);
            MetalNative.clearTexture(device.encoder().frame(), sceneColor.handle(), 0, 0, 0f, 0f, 0f, 1f, 0.0, false);

            pipeline.beginFrame(64, 64);
            pipeline.executeWorldPostChain(sceneColor, null, true, 0.75f, false);
            assertFalse(pipeline.hasFailed(), "Pipeline with SNORM/RG11B10F MRT + hardware MetalFX should succeed");

            device.encoder().copyTextureToBuffer(sceneColor, rb, 0L, 0, 0, 0, 64, 64);
            device.encoder().waitForGpuIdle();
            long p = rb.contentsAddress() + (32L * 64L + 32L) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(p));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(p + 2));
            assertTrue(r > 200, "Negative RGBA8_SNORM normal should survive round-trip (r=" + r + ")");
            assertTrue(b > 200, "Stage-scoped deferred colortex3 custom PNG + cloudHeight=192 should feed blue channel (b=" + b + ")");

            rb.close();
            sceneColor.close();
        }
    }

    private static void writeSampleIrisPackZip(Path zipPath) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("shaders/shaders.properties", """
            profile.LOW = !BLOOM_ENABLED EXPOSURE_BOOST=1.0
            profile.HIGH = BLOOM_ENABLED EXPOSURE_BOOST=1.5
            clouds = off
            separateAo = true
            """);
        entries.put("shaders/block.properties", """
            block.10008 = minecraft:water
            block.10001 = minecraft:oak_leaves minecraft:birch_leaves
            """);
        entries.put("shaders/lib/common.glsl", """
            #define BLOOM_ENABLED // Toggle bloom output
            #define EXPOSURE_BOOST 1.5 // [1.0 1.25 1.5 2.0]
            vec3 applyBoost(vec3 c) {
                float new = EXPOSURE_BOOST; // intentionally uses C++/Metal keyword 'new'
                return c * new;
            }
            """);
        entries.put("shaders/gbuffers_terrain.vsh", """
            #version 120
            varying vec2 texcoord;
            varying vec4 glcolor;
            void main() {
                gl_Position = ftransform();
                texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
                glcolor = gl_Color;
            }
            """);
        entries.put("shaders/gbuffers_terrain.fsh", """
            #version 120
            uniform sampler2D gtexture;
            uniform sampler2DShadow shadowtex0;
            varying vec2 texcoord;
            varying vec4 glcolor;
            /* DRAWBUFFERS:0 */
            void main() {
                vec4 albedo = texture2D(gtexture, texcoord) * glcolor;
                float vis = shadow2D(shadowtex0, vec3(texcoord, 0.5)).r;
                gl_FragData[0] = vec4(albedo.rgb * (0.5 + 0.5 * vis), albedo.a);
            }
            """);
        entries.put("shaders/composite.vsh", """
            #version 120
            varying vec2 texcoord;
            void main() {
                gl_Position = ftransform();
                texcoord = gl_MultiTexCoord0.st;
            }
            """);
        entries.put("shaders/composite.fsh", """
            #version 120
            #include "/lib/common.glsl"
            const int shadowMapResolution = 2048;
            const float sunPathRotation = -40.0;
            const int colortex0Format = RGBA16F;
            uniform sampler2D colortex0;
            uniform float rainStrength;
            varying vec2 texcoord;
            #ifdef BLOOM_ENABLED
            /* DRAWBUFFERS:01 */
            #else
            /* DRAWBUFFERS:0 */
            #endif
            void main() {
                vec3 color = texture2D(colortex0, texcoord).rgb;
                vec3 boosted = applyBoost(color) * (1.0 - 0.1 * rainStrength);
                gl_FragData[0] = vec4(boosted, 1.0);
                gl_FragData[1] = vec4(max(boosted - 0.8, 0.0), 1.0);
            }
            """);
        entries.put("shaders/composite1.csh", """
            #version 430 core
            layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
            uniform float frameTimeCounter;
            void main() {
                uvec3 gid = gl_GlobalInvocationID;
                float t = frameTimeCounter + float(gid.x);
                if (t < -1000.0) return;
            }
            """);
        entries.put("shaders/final.vsh", """
            #version 120
            varying vec2 texcoord;
            void main() {
                gl_Position = ftransform();
                texcoord = gl_MultiTexCoord0.st;
            }
            """);
        entries.put("shaders/final.fsh", """
            #version 120
            uniform sampler2D colortex0;
            varying vec2 texcoord;
            void main() {
                vec3 c = texture2D(colortex0, texcoord).rgb;
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }
            """);

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    @Test
    void shadowProjectionMatchesIrisZSpanAndTexelSnappingIsInvariant() {
        FrameUniforms u1 = new FrameUniforms();
        u1.setCameraPosition(10.125, 64.0, -5.25);
        u1.updateCelestialVectorsAndShadowMatrices(0.15f, -30.0f, 192.0f, 2.0f);

        // Exact OptiFine/Iris ortho(near=0.05, far=256.0) -> m22 = -2 / 255.95
        assertEquals(-2.0f / 255.95f, u1.shadowProjection.m22(), 1e-5f);
        assertEquals(1.0f / 192.0f, u1.shadowProjection.m00(), 1e-6f);

        // Move camera slightly within the same 2.0m shadow interval cell:
        // A fixed world point W transformed camera-relative by shadowModelView must remain locked!
        FrameUniforms u2 = new FrameUniforms();
        u2.setCameraPosition(10.375, 64.1, -5.15);
        u2.updateCelestialVectorsAndShadowMatrices(0.15f, -30.0f, 192.0f, 2.0f);

        org.joml.Vector4f p1 = new org.joml.Vector4f(50.0f - 10.125f, 70.0f - 64.0f, 20.0f - (-5.25f), 1.0f)
            .mul(u1.shadowModelView);
        org.joml.Vector4f p2 = new org.joml.Vector4f(50.0f - 10.375f, 70.0f - 64.1f, 20.0f - (-5.15f), 1.0f)
            .mul(u2.shadowModelView);

        // Snapped coordinates differ only by exact integer multiples of shadowIntervalSize (2.0m)!
        float dx = Math.abs(p2.x - p1.x);
        float dy = Math.abs(p2.y - p1.y);
        float dz = Math.abs(p2.z - p1.z);
        assertTrue(Math.abs(dx - Math.round(dx / 2.0f) * 2.0f) < 1e-4f, "X snap drift: " + dx);
        assertTrue(Math.abs(dy - Math.round(dy / 2.0f) * 2.0f) < 1e-4f, "Y snap drift: " + dy);
        assertTrue(Math.abs(dz - Math.round(dz / 2.0f) * 2.0f) < 1e-4f, "Z snap drift: " + dz);
    }

    @Test
    void shaderPropertiesResolvePerAttachmentBlendScaleAndShadowDirectives() {
        String raw = """
            scale.composite4 = 0.4
            shadowPlayer = true
            shadowBlockEntities = false
            shadow.culling = reversed
            blend.gbuffers_water = SRC_ALPHA ONE_MINUS_SRC_ALPHA ONE ONE_MINUS_SRC_ALPHA
            blend.gbuffers_water.colortex4 = off
            blend.gbuffers_water.colortex8 = off
            """;
        var props = dev.iridis.shaderpack.pack.ShaderProperties.parse(raw, "", "", "");
        assertTrue(props.shadowPlayerEnabled());
        assertTrue(props.shadowEntitiesEnabled());
        assertFalse(props.shadowBlockEntitiesEnabled());
        assertEquals(MetalConst.CULL_FRONT, props.shadowSolidCullMode());

        float[] sc = props.passViewportScale("composite4");
        assertEquals(0.4f, sc[0], 1e-5f);
        assertEquals(0.4f, sc[1], 1e-5f);

        int[] blendSpecs = props.resolvePerAttachmentBlend("gbuffers_water", new int[] { 0, 3, 4, 8 }, 1);
        assertNotNull(blendSpecs);
        assertEquals(20, blendSpecs.length);
        // colortex0 & colortex3 blended (SRC_ALPHA, ONE_MINUS_SRC_ALPHA, ONE, ONE_MINUS_SRC_ALPHA)
        assertEquals(1, blendSpecs[0]);
        assertEquals(MetalConst.BLEND_SRC_ALPHA, blendSpecs[1]);
        assertEquals(MetalConst.BLEND_ONE_MINUS_SRC_ALPHA, blendSpecs[2]);
        assertEquals(MetalConst.BLEND_ONE, blendSpecs[3]);
        assertEquals(MetalConst.BLEND_ONE_MINUS_SRC_ALPHA, blendSpecs[4]);
        assertEquals(1, blendSpecs[5]);
        // colortex4 & colortex8 explicitly off
        assertEquals(0, blendSpecs[10]);
        assertEquals(0, blendSpecs[15]);

        var directives = dev.iridis.shaderpack.pack.ShaderDirectives.parse(
            "const float shadowIntervalSize = 4.0;\nconst int shadowMapResolution = 2048;\n"
        );
        assertTrue(directives.hasShadowIntervalSize());
        assertEquals(4.0f, directives.shadowIntervalSize(), 1e-5f);
    }

    @Test
    void shadowFrustumBoundsKeepBehindCameraCastersAndCullIrrelevantRegions() {
        FrameUniforms u = new FrameUniforms();
        u.projection.identity().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, false);
        // Camera looking toward -Z (North)
        u.modelView.identity();
        u.setCameraPosition(0.0, 70.0, 0.0);
        // Morning sun shining from +Z/+Y (behind and above camera) toward -Z (ahead of camera)
        u.updateCelestialVectorsAndShadowMatrices(0.12f, -30.0f, 192.0f, 2.0f);
        u.recomputeDerivedMatrices();

        float[] bounds = new float[6];
        boolean ok = dev.iridis.shaderpack.runtime.ShadowTerrainBatchBuilder.computeShadowFrustumBounds(
            u, 192.0f,
            new org.joml.Matrix4f(),
            new org.joml.Vector4f(),
            new org.joml.Vector4f(),
            new org.joml.Vector4f(),
            bounds
        );
        assertTrue(ok, "Expected valid shadow frustum bounds");
        assertTrue(bounds[1] > bounds[0] && bounds[3] > bounds[2], "Expected non-empty XY shadow bounds");

        // Verify a tree right behind the player (along the sun direction) is INCLUDED in shadow bounds!
        org.joml.Vector3f sunDir = new org.joml.Vector3f(u.shadowLightPosition).normalize();
        org.joml.Vector4f behindTree = new org.joml.Vector4f(sunDir.x * 24.0f, sunDir.y * 24.0f, sunDir.z * 24.0f, 1.0f)
            .mul(u.shadowModelView);
        assertTrue(
            behindTree.x >= bounds[0] && behindTree.x <= bounds[1]
                && behindTree.y >= bounds[2] && behindTree.y <= bounds[3]
                && behindTree.z >= bounds[4] && behindTree.z <= bounds[5],
            "Tree between sun and player must never be culled from shadow pass"
        );

        // Verify a chunk far behind the camera frustum AWAY from the sun (opposite sun direction) is CULLED!
        org.joml.Vector4f deepOpposite = new org.joml.Vector4f(-sunDir.x * 260.0f, -sunDir.y * 260.0f, -sunDir.z * 260.0f, 1.0f)
            .mul(u.shadowModelView);
        assertTrue(deepOpposite.z < bounds[4],
            "Chunk strictly beyond camera frustum away from the sun should be culled (z=" + deepOpposite.z + ", minZ=" + bounds[4] + ")");
    }

    @Test
    void shaderLangScreenHierarchyProfileDetectionAndConstOptionOverridesWork() {
        String enLang = """
            # Profiles
            profile.LOW=§aLow
            profile.HIGH=§eHigh (Default)
            profile.comment=Select quality preset.\\nSecond line.
            screen.PERFORMANCE_SETTINGS=Performance Settings
            screen.PERFORMANCE_SETTINGS.comment=Tune GPU cost
            option.SHADOW_QUALITY=Shadow Quality
            option.SHADOW_QUALITY.comment=Controls shadow resolution
            value.SHADOW_QUALITY.0=Low
            value.SHADOW_QUALITY.2=High
            option.shadowDistance=Shadow Distance
            suffix.shadowDistance= Blocks
            option.info0=§bInfo Header
            value.info0.0=
            """;
        String deLang = """
            screen.PERFORMANCE_SETTINGS=Leistungseinstellungen
            """;
        var lang = dev.iridis.shaderpack.pack.ShaderLang.parse(enLang, deLang);
        assertEquals("Leistungseinstellungen", lang.screenTitle("PERFORMANCE_SETTINGS"));
        assertEquals("Tune GPU cost", lang.screenComment("PERFORMANCE_SETTINGS"));
        assertEquals("§eHigh (Default)", lang.profileLabel("HIGH"));
        assertEquals("§7Custom", lang.profileLabel(null));
        assertTrue(lang.profileComment().contains("\nSecond line."));
        assertEquals("Shadow Quality", lang.optionLabel("SHADOW_QUALITY"));
        assertEquals("Controls shadow resolution", lang.optionComment("SHADOW_QUALITY"));

        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/shaders.properties", """
            profile.LOW = SHADOW_QUALITY=0 shadowDistance=96.0
            profile.HIGH = SHADOW_QUALITY=2 shadowDistance=192.0
            screen = <profile> <empty> [PERFORMANCE_SETTINGS]
            screen.PERFORMANCE_SETTINGS = SHADOW_QUALITY shadowDistance info0
            """);
        files.put("shaders/lang/en_US.lang", enLang);
        files.put("shaders/lang/de_de.lang", deLang);
        files.put("shaders/lib/common.glsl", """
            #define SHADOW_QUALITY 2 //[0 1 2]
            const float shadowDistance = 192.0; //[64.0 96.0 128.0 192.0]
            """);
        files.put("shaders/final.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/final.fsh", """
            #version 120
            #include "/lib/common.glsl"
            uniform sampler2D colortex0;
            varying vec2 uv;
            void main() { gl_FragColor = vec4(texture2D(colortex0, uv).rgb, 1.0); }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles("HierarchyTestPack", null, files);
        assertTrue(pack.options().containsKey("shadowDistance"), "const float shadowDistance option must be discovered");
        var sdOpt = pack.options().get("shadowDistance");
        assertEquals(dev.iridis.shaderpack.pack.ShaderOption.Kind.CONST_VALUE, sdOpt.kind());
        assertEquals("192.0", sdOpt.defaultValue());
        assertEquals(List.of("64.0", "96.0", "128.0", "192.0"), sdOpt.allowedValues());
        assertEquals("192.0 Blocks", lang.valueLabel(sdOpt, "192.0"));

        var loadedLang = pack.loadLang("de_DE");
        assertEquals("Leistungseinstellungen", loadedLang.screenTitle("PERFORMANCE_SETTINGS"));
        assertEquals("Shadow Quality", loadedLang.optionLabel("SHADOW_QUALITY"));

        var props = pack.properties();
        assertTrue(props.hasScreenHierarchy());
        assertEquals(List.of("<profile>", "<empty>", "[PERFORMANCE_SETTINGS]"), props.screenElements(null));
        assertEquals(List.of("SHADOW_QUALITY", "shadowDistance", "info0"), props.screenElements("PERFORMANCE_SETTINGS"));
        assertEquals(List.of("LOW", "HIGH"), props.profileNames());
        assertEquals("HIGH", props.detectActiveProfile(pack.options(), Map.of()));
        assertEquals("LOW", props.detectActiveProfile(pack.options(), Map.of("SHADOW_QUALITY", "0", "shadowDistance", "96.0")));
        assertNull(props.detectActiveProfile(pack.options(), Map.of("SHADOW_QUALITY", "1")));

        // Verify overriding const float shadowDistance rewrites GLSL AND updates compiled ShaderDirectives!
        var report = ShaderPackCompiler.compileDimension(pack, "world0", Map.of("shadowDistance", "96.0"), true);
        assertTrue(report.allSucceeded(), "Pack with const option override must compile cleanly: " + report.failures());
        assertEquals(96.0f, report.programs().get("final").directives().shadowDistance(), 1e-4f, "shadowDistance directive must reflect override");
    }

    @Test
    void hardwareMetalFxTemporalAndMotionVectorsExecuteAcrossMovingFrames(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        // Verify config backward compatibility + MetalFxMode persistence
        Path cfgDir = tempDir.resolve("cfg");
        Files.createDirectories(cfgDir);
        Files.writeString(cfgDir.resolve("iridis.properties"), "metalFxEnabled=true\nrenderScale=0.5\n");
        var legacyCfg = dev.iridis.shaderpack.runtime.IridisShaderpackConfig.load(cfgDir);
        assertEquals(dev.iridis.shaderpack.runtime.IridisShaderpackConfig.MetalFxMode.TEMPORAL, legacyCfg.metalFxMode());
        legacyCfg.setMetalFxMode(dev.iridis.shaderpack.runtime.IridisShaderpackConfig.MetalFxMode.SPATIAL);
        legacyCfg.save(cfgDir);
        var reloadedCfg = dev.iridis.shaderpack.runtime.IridisShaderpackConfig.load(cfgDir);
        assertEquals(dev.iridis.shaderpack.runtime.IridisShaderpackConfig.MetalFxMode.SPATIAL, reloadedCfg.metalFxMode());

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true)) {
            Assumptions.assumeTrue(device.supportsMetalFxTemporal(), "Requires MetalFX Temporal support");
            ShaderPack pack = dev.iridis.shaderpack.pack.BuiltInShaderPacks.createEnhancedPack();
            try (ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 128, 128)) {
                MetalTexture sceneColor = (MetalTexture) device.createTexture(
                    "mfx_temp_sc",
                    com.mojang.renderpearl.api.textures.GpuTexture.USAGE_RENDER_ATTACHMENT
                        | com.mojang.renderpearl.api.textures.GpuTexture.USAGE_TEXTURE_BINDING
                        | com.mojang.renderpearl.api.textures.GpuTexture.USAGE_COPY_SRC
                        | com.mojang.renderpearl.api.textures.GpuTexture.USAGE_COPY_DST,
                    GpuFormat.RGBA8_UNORM, 128, 128, 1, 1
                );
                MetalTexture sceneDepth = device.createExtendedTexture(
                    "mfx_temp_sd", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, 128, 128, 1, 1,
                    MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
                );
                MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "mfx_temp_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 128L * 128L * 4L);

                for (int f = 0; f < 3; f++) {
                    MetalNative.clearTexture(device.encoder().frame(), sceneColor.handle(), 0, 0, 0.25f, 0.65f, 0.95f, 1.0f, 0.0, false);
                    MetalNative.clearTexture(device.encoder().frame(), sceneDepth.handle(), 0, 0, 0f, 0f, 0f, 0f, 0.5, true);
                    pipeline.beginFrame(128, 128);
                    pipeline.uniforms().projection.identity().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f, false);
                    pipeline.uniforms().modelView.identity().rotateY((float) Math.toRadians(f * 1.5));
                    pipeline.uniforms().setCameraPosition(f * 0.25, 70.0, 0.0);
                    pipeline.uniforms().recomputeDerivedMatrices();
                    pipeline.executeWorldPreComposite(
                        sceneColor, sceneDepth, null, null, List.of(), List.of(), List.of(),
                        true, true, 0.5f, false
                    );
                    pipeline.finishWorldFrame(sceneColor);
                    assertFalse(pipeline.hasFailed(), "Temporal MetalFX frame " + f + " must succeed");
                }
                assertEquals("MetalFX Temporal", pipeline.activeMetalFxLabel());

                device.encoder().copyTextureToBuffer(sceneColor, rb, 0L, 0, 0, 0, 128, 128);
                device.encoder().waitForGpuIdle();
                long px = rb.contentsAddress() + (64L * 128L + 64L) * 4L;
                int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 2));
                assertTrue(b > 140, "Expected preserved bright blue channel after Temporal MetalFX, got B=" + b);

                rb.close();
                sceneDepth.close();
                sceneColor.close();
            }
        }
    }

    @Test
    void directSsboTerrainMergedEarlyZSkyAndSubrectScaledPassValidateOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        // Verify world-Y clamping tightens downward-looking shadow frustum bounds cleanly
        FrameUniforms u = new FrameUniforms();
        u.projection.identity().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, false);
        u.modelView.identity().rotateX((float) Math.toRadians(60.0)); // Looking steeply downward
        u.setCameraPosition(0.0, 70.0, 0.0);
        u.updateCelestialVectorsAndShadowMatrices(0.10f, -30.0f, 192.0f, 2.0f);
        u.recomputeDerivedMatrices();
        float[] unclamped = new float[6];
        float[] clamped = new float[6];
        dev.iridis.shaderpack.runtime.ShadowTerrainBatchBuilder.computeShadowFrustumBounds(
            u, 192.0f, -400.0f, 400.0f, new org.joml.Matrix4f(), new org.joml.Vector4f(), new org.joml.Vector4f(), new org.joml.Vector4f(), unclamped
        );
        dev.iridis.shaderpack.runtime.ShadowTerrainBatchBuilder.computeShadowFrustumBounds(
            u, 192.0f, -134.0f, 250.0f, new org.joml.Matrix4f(), new org.joml.Vector4f(), new org.joml.Vector4f(), new org.joml.Vector4f(), clamped
        );
        assertTrue(clamped[4] >= unclamped[4] - 1e-4f, "Clamping world Y must not expand shadow minZ");

        // End-to-end GPU test exercising direct device const uint4* terrain SSBO, MRT HSR SOLID +
        // single-pass CUTOUT, merged in-pass Early-Z COMPARE_EQUAL gbuffers_skybasic (z=1.0), and
        // scaled subrect TBDR fullscreen pass (scale.composite = 0.4) under Metal API validation!
        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/shaders.properties", "scale.composite = 0.4\n");
        files.put("shaders/shadow.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/shadow.fsh", """
            #version 120
            uniform sampler2D tex;
            varying vec2 uv;
            /* DRAWBUFFERS:0 */
            void main() { gl_FragData[0] = texture2D(tex, uv); }
            """);
        files.put("shaders/gbuffers_skybasic.vsh", """
            #version 120
            void main() { gl_Position = ftransform(); }
            """);
        files.put("shaders/gbuffers_skybasic.fsh", """
            #version 120
            /* DRAWBUFFERS:0 */
            void main() { gl_FragData[0] = vec4(0.1, 0.2, 0.95, 1.0); }
            """);
        files.put("shaders/gbuffers_terrain.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/gbuffers_terrain.fsh", """
            #version 120
            uniform sampler2D tex;
            varying vec2 uv;
            /* DRAWBUFFERS:02 */
            void main() {
                gl_FragData[0] = vec4(0.2, 0.85, 0.3, texture2D(tex, uv).a);
                gl_FragData[1] = vec4(0.5, 0.5, 1.0, 1.0);
            }
            """);
        files.put("shaders/composite.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/composite.fsh", """
            #version 120
            uniform sampler2D colortex0;
            varying vec2 uv;
            /* DRAWBUFFERS:1 */
            void main() { gl_FragData[0] = texture2D(colortex0, uv); }
            """);
        files.put("shaders/final.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/final.fsh", """
            #version 120
            uniform sampler2D colortex0;
            uniform sampler2D colortex1;
            varying vec2 uv;
            void main() {
                vec3 c = texture2D(colortex0, uv).rgb;
                vec3 b = texture2D(colortex1, uv * 0.4).rgb;
                gl_FragColor = vec4(mix(c, b, 0.15), 1.0);
            }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles("Alpha8MergedSkySsboPack", null, files);
        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 128, 128)) {
            assertTrue(pipeline.compilationReport().allSucceeded(), "Unexpected failures: " + pipeline.compilationReport().failures());

            MetalBuffer chunkInfos = (MetalBuffer) device.createBuffer(() -> "a8_ci", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE, 256);
            ByteBuffer ci = MemoryUtil.memByteBuffer(chunkInfos.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
            ci.putInt(0, 0); ci.putInt(4, 70); ci.putInt(8, 0); ci.putFloat(12, 1.0f); ci.putInt(16, 0); ci.putInt(20, 2);

            MetalBuffer idxBuf = (MetalBuffer) device.createBuffer(() -> "a8_idx", GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_MAP_WRITE, 256);
            ByteBuffer ib = MemoryUtil.memByteBuffer(idxBuf.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
            ib.putShort(0, (short) 0); ib.putShort(2, (short) 1); ib.putShort(4, (short) 2);
            ib.putShort(6, (short) 2); ib.putShort(8, (short) 3); ib.putShort(10, (short) 0);

            MetalBuffer cmdBuf = (MetalBuffer) device.createBuffer(() -> "a8_cmd", GpuBuffer.USAGE_MAP_WRITE, 256);
            ByteBuffer cb = MemoryUtil.memByteBuffer(cmdBuf.contentsAddress(), 256).order(ByteOrder.LITTLE_ENDIAN);
            cb.putInt(0, 6); cb.putInt(4, 1); cb.putInt(8, 0); cb.putInt(12, 0); cb.putInt(16, 0);

            MetalBuffer cutoutTvb = buildSingleTerrainQuadBuffer(device, -2.0f, 12.0f, 0);
            var batch = new dev.iridis.shaderpack.runtime.TerrainDrawFrame.Batch(cutoutTvb, 0, 160, idxBuf, 0, MetalConst.INDEX_UINT16, cmdBuf, 0, 1);
            var terrain = new dev.iridis.shaderpack.runtime.TerrainDrawFrame(
                chunkInfos, 0L, List.of(), List.of(batch), List.of(),
                pipeline.targets().defaultWhiteTex().handle(),
                pipeline.targets().defaultWhiteTex().handle(), 2048, 2048
            );

            MetalTexture sceneColor = device.createExtendedTexture("a8_sc", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 128, 128, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_STORAGE);
            MetalTexture sceneDepth = device.createExtendedTexture("a8_sd", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, 128, 128, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE);
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "a8_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 128L * 128L * 4L);

            pipeline.beginFrame(128, 128);
            pipeline.uniforms().projection.identity().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f, false);
            pipeline.uniforms().modelView.identity().rotateX((float) Math.toRadians(20.0));
            pipeline.uniforms().setCameraPosition(0.0, 72.0, 0.0);
            pipeline.uniforms().updateCelestialVectorsAndShadowMatrices(0.10f, -30.0f, 128.0f);
            pipeline.uniforms().recomputeDerivedMatrices();

            pipeline.executeWorldFrame(sceneColor, sceneDepth, terrain, false, 1.0f, false);
            assertFalse(pipeline.hasFailed(), "Merged TBDR terrain + Early-Z sky + subrect scaled pass must succeed");

            device.encoder().copyTextureToBuffer(sceneColor, rb, 0L, 0, 0, 0, 128, 128);
            device.encoder().waitForGpuIdle();
            long terrainPx = rb.contentsAddress() + (18L * 128L + 64L) * 4L;
            int terrainG = Byte.toUnsignedInt(MemoryUtil.memGetByte(terrainPx + 1));
            assertTrue(terrainG > 170, "Expected green cutout terrain rendered via SSBO, got G=" + terrainG);
            long skyPx = rb.contentsAddress() + (116L * 128L + 64L) * 4L;
            int skyB = Byte.toUnsignedInt(MemoryUtil.memGetByte(skyPx + 2));
            assertTrue(skyB > 180, "Expected blue sky rendered inside terrain TBDR pass at depth==1.0, got B=" + skyB);

            rb.close(); sceneDepth.close(); sceneColor.close();
            cutoutTvb.close(); cmdBuf.close(); idxBuf.close(); chunkInfos.close();
        }
    }

    @Test
    void customUniformEngineBlissSolasCompatAndPhaseCustomTextureHandoffWorkOnMetal() throws Exception {
        // Tiny 2x2 bright-blue PNG for texture.composite.colortex6 handoff verification
        var img = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 2; x++) {
                img.setRGB(x, y, 0xFF0000FF); // R=0, G=0, B=255
            }
        }
        var pngOut = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", pngOut);

        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/lib/settings.glsl", """
            // #define TAA_UPSCALING
            #define BLEND_FACTOR 0.12
            // #define TRANSLUCENT_ENTITIES
            #define OTHER_FLAG
            """);
        files.put("shaders/shaders.properties", """
            program.composite5.enabled = TAA_UPSCALING
            program.world0/gbuffers_entities_translucent.enabled = TRANSLUCENT_ENTITIES && IS_IRIS
            texture.composite.colortex6 = texture/blueNoise.png
            variable.float.timeAmin = frac(sunAngle - 0.033333333)
            uniform.float.timeBrightness = max(sin(sunAngle * 6.28318530718), 0.0)
            uniform.float.isDesert = smooth(2, if(in(biome, BIOME_DESERT), 1, 0), 10, 10)
            uniform.float.isSnowy = smooth(2, if(in(biome, BIOME_SNOWY_PLAINS), 1, 0), 10, 10)
            uniform.vec2.view_res = vec2(viewWidth, viewHeight)
            variable.float.sh00 = shadowModelView.0.0
            uniform.float.proj11 = gbufferProjection.1.1
            variable.float.Currenthealth = currentPlayerHealth * maxPlayerHealth
            uniform.float.oneHeart = smooth(if(Currenthealth <= 2.0 && currentPlayerHealth > -1.0, 1, 0), 0.0, 1.0)
            """);
        // Disabled pass still carries global colortex1Format = RGBA16
        files.put("shaders/world0/composite5.vsh", """
            #version 120
            void main() { gl_Position = ftransform(); }
            """);
        files.put("shaders/world0/composite5.fsh", """
            #version 120
            /* const int colortex1Format = RGBA16; */
            void main() { gl_FragData[0] = vec4(1.0); }
            """);
        // Tests cross-stage uniform/global name collision (`sunVec`), `sampler` parameter keyword,
        // `uniform sampler2D texture;`, and GLSL 120 user-defined `tanh` / `fma` functions.
        files.put("shaders/world0/deferred.vsh", """
            #version 120
            uniform mat4 gbufferModelViewInverse;
            uniform vec3 sunPosition;
            varying vec2 uv;
            vec3 sunVec = normalize(mat3(gbufferModelViewInverse) * sunPosition);
            float tanh(float x) { return (exp(x) - exp(-x)) / (exp(x) + exp(-x)); }
            void main() {
                gl_Position = ftransform();
                uv = gl_MultiTexCoord0.xy;
                float t = tanh(sunVec.y);
                if (t < -99.0) uv = vec2(0.0);
            }
            """);
        files.put("shaders/world0/deferred.fsh", """
            #version 120
            uniform vec3 sunVec;
            uniform sampler2D texture;
            uniform float timeBrightness;
            uniform float oneHeart;
            uniform float proj11;
            uniform vec2 view_res;
            varying vec2 uv;
            vec4 sampleHelper(sampler2D sampler, vec2 c) { return texture2D(sampler, c); }
            float fma(float a, float b, float c) { return a * b + c; }
            /* RENDERTARGETS:0 */
            void main() {
                vec4 t = sampleHelper(texture, uv);
                float ok = (timeBrightness > 0.9 && oneHeart < 0.01 && proj11 > 0.5 && view_res.x > 60.0) ? 1.0 : 0.0;
                gl_FragData[0] = vec4(fma(ok, 0.5, 0.5) * t.r, ok, sunVec.y * 0.0, 1.0);
            }
            """);
        // Composite0 reads blueNoise from texture.composite.colortex6 (B=1.0) into colortex0.b
        files.put("shaders/world0/composite.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/world0/composite.fsh", """
            #version 120
            uniform sampler2D colortex0;
            uniform sampler2D colortex6;
            varying vec2 uv;
            /* DRAWBUFFERS:0 */
            void main() {
                vec3 base = texture2D(colortex0, uv).rgb;
                float blueNoiseB = texture2D(colortex6, uv).b;
                gl_FragData[0] = vec4(base.r, base.g, blueNoiseB, 1.0);
            }
            """);
        // Composite1 writes bright GREEN (0, 1, 0) into colortex6 (just like Bliss bloom pass!)
        files.put("shaders/world0/composite1.vsh", """
            #version 120
            void main() { gl_Position = ftransform(); }
            """);
        files.put("shaders/world0/composite1.fsh", """
            #version 120
            /* DRAWBUFFERS:6 */
            void main() { gl_FragData[0] = vec4(0.0, 1.0, 0.0, 1.0); }
            """);
        // Final reads colortex0.r/b (custom uniforms + blueNoise before bloom) AND colortex6.g (bloom after write!)
        files.put("shaders/world0/final.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/world0/final.fsh", """
            #version 120
            uniform sampler2D colortex0;
            uniform sampler2D colortex6;
            varying vec2 uv;
            void main() {
                vec3 c0 = texture2D(colortex0, uv).rgb;
                vec3 bloom = texture2D(colortex6, uv).rgb;
                gl_FragColor = vec4(c0.r, bloom.g, c0.b, 1.0);
            }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles(
            "Alpha9BlissSolasCompatPack", null, files,
            Map.of("shaders/texture/blueNoise.png", pngOut.toByteArray())
        );
        // Verify newline-safe OPTION_DEFINE parsing: commented TAA_UPSCALING must NOT swallow next line!
        assertEquals("false", pack.options().get("TAA_UPSCALING").defaultValue());
        assertEquals("false", pack.options().get("TRANSLUCENT_ENTITIES").defaultValue());

        // Verify gl_TextureMatrix[1] maps raw [0..240] lightmap coords -> [0.03125..0.96875]
        FrameUniforms lmCheck = new FrameUniforms();
        org.joml.Vector4f lmMin = new org.joml.Vector4f(0.0f, 0.0f, 0.0f, 1.0f).mul(lmCheck.textureMatrix[1]);
        org.joml.Vector4f lmMax = new org.joml.Vector4f(240.0f, 240.0f, 0.0f, 1.0f).mul(lmCheck.textureMatrix[1]);
        assertEquals(0.03125f, lmMin.x, 1e-5f);
        assertEquals(0.96875f, lmMax.y, 1e-5f);

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 64, 64)) {
            assertTrue(pipeline.compilationReport().allSucceeded(),
                "Unexpected failures: " + pipeline.compilationReport().failures());
            assertFalse(pipeline.compilationReport().programs().containsKey("composite5"),
                "composite5 should be disabled when TAA_UPSCALING is false");
            assertEquals(MetalConst.FMT_RGBA16_UNORM, pipeline.targets().formatOf(1),
                "Disabled composite5.fsh must still supply colortex1Format = RGBA16");

            MetalTexture outTex = device.createExtendedTexture("a9_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 64, 64, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE);
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "a9_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 64L * 64L * 4L);

            pipeline.beginFrame(64, 64);
            pipeline.uniforms().projection.identity().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f, false);
            pipeline.uniforms().sunAngle = 0.25f;
            pipeline.uniforms().biomeId = 2; // BIOME_DESERT
            pipeline.uniforms().playerHealth = 20.0f;
            pipeline.uniforms().playerMaxHealth = 20.0f;
            pipeline.executePostChain(outTex);
            assertFalse(pipeline.hasFailed(), "Alpha 9 pipeline should execute without failure");

            // Verify Solas duplicate smooth(2, ...) IDs stay isolated per uniform!
            assertEquals(1.0f, pipeline.uniforms().customUniform("isDesert")[0], 1e-4f);
            assertEquals(0.0f, pipeline.uniforms().customUniform("isSnowy")[0], 1e-4f);

            device.encoder().copyTextureToBuffer(outTex, rb, 0L, 0, 0, 0, 64, 64);
            device.encoder().waitForGpuIdle();
            long px = rb.contentsAddress() + (32L * 64L + 32L) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(px));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 1));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 2));
            assertTrue(r > 230, "Custom uniforms + fma + texture rename must produce R>230, got R=" + r);
            assertTrue(g > 230, "colortex6 after composite1 write must read render target G=1 (not blueNoise), got G=" + g);
            assertTrue(b > 230, "colortex6 before composite1 write must read blueNoise B=1, got B=" + b);

            rb.close();
            outTex.close();
        }
    }

    @Test
    void nextGenComputeCustomImages1d3dAndSsboExecuteOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/shaders.properties", """
            iris.features.optional = CUSTOM_IMAGES COMPUTE_SHADERS SSBO BLOCK_EMISSION_ATTRIBUTE
            #if defined IRIS_FEATURE_CUSTOM_IMAGES && defined IRIS_FEATURE_COMPUTE_SHADERS && defined IRIS_FEATURE_SSBO && !defined MC_OS_MAC
            image.lut_img = lut_sampler RG_INTEGER RG32UI UNSIGNED_INT false false 16
            image.voxel_img = voxel_sampler RED_INTEGER R16UI UNSIGNED_SHORT true false 16 16 16
            image.lpv_img = lpv_sampler RGBA RGBA16F HALF_FLOAT false false 16 16 16
            bufferObject.0 = 1024
            #endif
            """);
        // Runs ONCE on first frame: writes lookup value (255u, 128u) into 1D RG32UI image AND increments SSBO setupCount.
        files.put("shaders/world0/setup.csh", """
            #version 430 compatibility
            layout(local_size_x = 8, local_size_y = 1, local_size_z = 1) in;
            const ivec3 workGroups = ivec3(2, 1, 1);
            layout(rg32ui) uniform writeonly uimage1D lut_img;
            layout(std430, binding = 0) buffer LightStats {
                vec4 tint;
                uint setupRuns;
                uint compRuns;
            } stats;
            void main() {
                int idx = int(gl_GlobalInvocationID.x);
                imageStore(lut_img, idx, uvec4(255u, 128u, 0u, 0u));
                if (idx == 0) {
                    stats.tint = vec4(0.0, 0.0, 1.0, 1.0);
                    atomicAdd(stats.setupRuns, 1u);
                }
            }
            """);
        // Runs EVERY frame: verifies per-frame cleared 3D R16UI voxel_img is 0, reads 1D lut_img, uses shared memory +
        // barrier() to write 3D RGBA16F lpv_img (without explicit GLSL format qualifier -> resolved from shaders.properties!),
        // and increments SSBO compRuns.
        files.put("shaders/world0/shadowcomp.csh", """
            #version 430 compatibility
            layout(local_size_x = 4, local_size_y = 4, local_size_z = 4) in;
            const ivec3 workGroups = ivec3(4, 4, 4);
            shared vec4 sharedLight[64];
            layout(rg32ui) uniform readonly uimage1D lut_img;
            uniform usampler3D voxel_sampler;
            writeonly uniform image3D lpv_img;
            uniform int frameCounter;
            layout(std430, binding = 0) buffer LightStats {
                vec4 tint;
                uint setupRuns;
                uint compRuns;
            } stats;
            void main() {
                ivec3 pos = ivec3(gl_GlobalInvocationID);
                uint vox = texelFetch(voxel_sampler, pos, 0).r;
                uvec2 lut = imageLoad(lut_img, 3).rg;
                float lutOk = (lut.x == 255u && lut.y == 128u && vox == 0u) ? 1.0 : 0.0;
                uint lid = gl_LocalInvocationIndex;
                sharedLight[lid] = vec4(lutOk, 1.0, 0.0, 1.0);
                barrier();
                vec4 val = sharedLight[lid ^ 1u];
                imageStore(lpv_img, pos, val);
                if (all(equal(pos, ivec3(0)))) {
                    atomicAdd(stats.compRuns, 1u);
                }
            }
            """);
        files.put("shaders/world0/final.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/world0/final.fsh", """
            #version 430 compatibility
            uniform usampler1D lut_sampler;
            uniform sampler3D lpv_sampler;
            layout(std430, binding = 0) readonly buffer LightStats {
                vec4 tint;
                uint setupRuns;
                uint compRuns;
            } stats;
            varying vec2 uv;
            void main() {
                uvec2 lutVal = texelFetch(lut_sampler, 5, 0).rg;
                vec4 lpvVal = texture(lpv_sampler, vec3(uv, 0.5));
                float r = (lutVal.x == 255u && stats.setupRuns == 1u) ? lpvVal.r : 0.0;
                float g = lpvVal.g;
                float b = (stats.compRuns >= 2u) ? stats.tint.b : 0.0;
                gl_FragColor = vec4(r, g, b, 1.0);
            }
            """);

        ShaderPack pack = ShaderPack.fromInMemoryFiles("Alpha020ComputeSsboImagesPack", null, files);
        assertEquals(3, pack.properties().customImages().size());
        assertEquals(1, pack.properties().bufferObjects().size());
        assertTrue(pack.properties().enabledIrisFeatures().contains("COMPUTE_SHADERS"));
        assertTrue(pack.properties().enabledIrisFeatures().contains("CUSTOM_IMAGES"));
        assertTrue(pack.properties().enabledIrisFeatures().contains("SSBO"));

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipeline = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 64, 64)) {
            assertTrue(pipeline.compilationReport().allSucceeded(),
                "Unexpected failures: " + pipeline.compilationReport().failures());
            assertEquals(3, pipeline.targets().customImageCount());
            assertEquals(1, pipeline.targets().ssboCount());

            MetalTexture outTex = device.createExtendedTexture(
                "v020_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM,
                64, 64, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "v020_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 64L * 64L * 4L);

            // Execute TWO frames to confirm setup.csh runs strictly ONCE (setupRuns == 1) while shadowcomp.csh runs every frame (compRuns == 2)!
            for (int f = 0; f < 2; f++) {
                pipeline.beginFrame(64, 64);
                pipeline.executePostChain(outTex);
                assertFalse(pipeline.hasFailed(), "Frame " + f + " failed");
            }

            device.encoder().copyTextureToBuffer(outTex, rb, 0L, 0, 0, 0, 64, 64);
            device.encoder().waitForGpuIdle();
            long px = rb.contentsAddress() + (32L * 64L + 32L) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(px));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 1));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 2));
            assertTrue(r > 230, "1D RG32UI setup.csh (once) + per-frame 3D R16UI clear must produce R>230, got R=" + r);
            assertTrue(g > 230, "3D RGBA16F shadowcomp.csh shared-memory + sampler3D must produce G>230, got G=" + g);
            assertTrue(b > 230, "SSBO bufferObject.0 round-trip across 2 frames must produce B>230, got B=" + b);

            rb.close();
            outTex.close();
        }
    }

    @Test
    void haltonTemporalJitterAndLabPbrAtlasSamplingWorkOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");

        // 1. Verify Halton(2,3) projection jitter preserves unjitteredProjection cleanly
        FrameUniforms u = new FrameUniforms();
        u.projection.identity().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f);
        float origM20 = u.projection.m20();
        float origM21 = u.projection.m21();
        float jx = FrameUniforms.halton(3, 2) - 0.5f;
        float jy = FrameUniforms.halton(3, 3) - 0.5f;
        assertTrue(jx >= -0.5f && jx < 0.5f && jy >= -0.5f && jy < 0.5f);
        u.applyTemporalSubpixelJitter(jx, jy, 1920, 1080);
        assertEquals(origM20, u.unjitteredProjection.m20(), 1e-6f);
        assertEquals(origM21, u.unjitteredProjection.m21(), 1e-6f);
        assertEquals(-jx, u.jitterOffsetX, 1e-6f);
        assertEquals(-jy, u.jitterOffsetY, 1e-6f);
        assertNotEquals(origM20, u.projection.m20());

        // 2. Verify LabPBR normals & specular custom atlas handles bind cleanly when supplied on TerrainDrawFrame
        Map<String, String> files = new LinkedHashMap<>();
        files.put("shaders/final.vsh", """
            #version 120
            varying vec2 uv;
            void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }
            """);
        files.put("shaders/final.fsh", """
            #version 120
            uniform sampler2D normals;
            uniform sampler2D specular;
            varying vec2 uv;
            void main() {
                vec3 n = texture2D(normals, uv).rgb;
                vec3 s = texture2D(specular, uv).rgb;
                gl_FragColor = vec4(n.r, s.g, n.b, 1.0);
            }
            """);
        ShaderPack pack = ShaderPack.fromInMemoryFiles("LabPbrCheckPack", null, files);
        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipe = ShaderPackPipeline.build(device, pack, "world0", Map.of(), 32, 32)) {
            MetalTexture pbrNorm = device.createExtendedTexture("pbr_n", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 4, 4, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
            MetalTexture pbrSpec = device.createExtendedTexture("pbr_s", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 4, 4, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
            MetalTexture sceneCol = device.createExtendedTexture("pbr_sc", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 32, 32, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
            MetalTexture sceneDepth = device.createExtendedTexture("pbr_sd", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, 32, 32, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "pbr_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 32L * 32L * 4L);

            var enc = device.encoder();
            enc.clearColorTexture(pbrNorm, new org.joml.Vector4f(0.9f, 0.5f, 0.8f, 1.0f));
            enc.clearColorTexture(pbrSpec, new org.joml.Vector4f(0.1f, 0.85f, 0.2f, 1.0f));
            enc.clearColorTexture(sceneCol, new org.joml.Vector4f(0f, 0f, 0f, 1f));
            enc.clearDepthTexture(sceneDepth, 0.5);

            var terrain = new dev.iridis.shaderpack.runtime.TerrainDrawFrame(
                null, 0L, List.of(), List.of(), List.of(),
                0L, 0L, 4, 4, null, null, 0L, null, null, null, 0,
                pbrNorm.handle(), pbrSpec.handle()
            );
            pipe.beginFrame(32, 32);
            pipe.executeWorldFrame(sceneCol, sceneDepth, terrain, false, 1.0f, false);
            assertFalse(pipe.hasFailed());
            enc.copyTextureToBuffer(sceneCol, rb, 0L, 0, 0, 0, 32, 32);
            enc.waitForGpuIdle();

            long px = rb.contentsAddress() + (16L * 32L + 16L) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(px));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 1));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 2));
            assertTrue(r > 215, "LabPBR normal atlas R should be ~230, got " + r);
            assertTrue(g > 200, "LabPBR specular atlas G should be ~217, got " + g);
            assertTrue(b > 190, "LabPBR normal atlas B should be ~204, got " + b);

            rb.close();
            sceneDepth.close();
            sceneCol.close();
            pbrSpec.close();
            pbrNorm.close();
        }
    }

    @Test
    void iridisRtHardwareRayTracingCompilesAndExecutesOnMetal() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");
        ShaderPack rtPack = BuiltInShaderPacks.createRtPack();
        assertTrue(BuiltInShaderPacks.isRtPack(rtPack));
        assertTrue(rtPack.options().containsKey("RT_GI_STRENGTH"), "Iridis RT must expose live shaderpack options");
        assertTrue(rtPack.properties().mappedBlockCount() > 50, "Iridis RT must map Auto-PBR & colored emitter block IDs");

        MetalNative.load();
        long ctx = MetalNative.contextCreate();
        try (MetalDevice device = new MetalDevice(ctx, true);
             ShaderPackPipeline pipe = ShaderPackPipeline.build(device, rtPack, "world0", Map.of(), 128, 128)) {
            assertTrue(pipe.isRayTracingActive(), "Iridis RT pack must activate native Metal RT pipeline");
            assertTrue(pipe.hasTerrainPasses(), "Iridis RT must capture terrain passes");
            assertFalse(pipe.hasShadowPass(), "Iridis RT replaces raster shadow maps with hardware RT");
            assertNotNull(pipe.rtRenderer());

            MetalTexture outTex = device.createExtendedTexture(
                "rt_e2e_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM,
                128, 128, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalBuffer rb = (MetalBuffer) device.createBuffer(
                () -> "rt_e2e_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 128L * 128L * 4L
            );

            FrameUniforms u = pipe.uniforms();
            u.modelView.identity();
            u.projection.identity().perspective((float) Math.toRadians(70.0), 1.0f, 0.05f, 256.0f);
            u.updateCelestialVectorsAndShadowMatrices(0.08f, -28.0f, 128.0f, 2.0f);
            u.skyColor.set(0.45f, 0.68f, 1.0f);
            u.fogColor.set(0.75f, 0.85f, 1.0f);

            // Run 2 frames to verify temporal history + MTL4FXTemporalDenoisedScaler + AgX tonemap under Metal Validation
            for (int f = 0; f < 2; f++) {
                pipe.beginFrame(128, 128);
                pipe.rtRenderer().executeStandaloneTestFrame(u, outTex, null);
                assertFalse(pipe.hasFailed(), "Iridis RT frame " + f + " failed");
            }

            device.encoder().copyTextureToBuffer(outTex, rb, 0L, 0, 0, 0, 128, 128);
            device.encoder().waitForGpuIdle();

            // Upper sky pixel (OpenGL-oriented sceneColor: visual top is row 112) should show rich daytime Rayleigh blue sky
            long px = rb.contentsAddress() + (112L * 128L + 64L) * 4L;
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(px));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 1));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(px + 2));
            assertTrue(b > 110 && b > r, "Iridis RT daytime sky must render bright Rayleigh blue, got RGB=(" + r + "," + g + "," + b + ")");

            rb.close();
            outTex.close();
        }
    }
}
