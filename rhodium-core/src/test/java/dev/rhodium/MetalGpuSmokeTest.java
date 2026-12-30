package dev.rhodium;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.rhodium.backend.MetalBackend;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalCommandEncoder;
import dev.rhodium.backend.MetalComputePipeline;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalRenderPipeline;
import dev.rhodium.backend.MetalTexture;
import dev.rhodium.backend.MetalTextureView;
import dev.rhodium.config.RhodiumCoreConfig;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import dev.rhodium.pacing.FramePacer;
import dev.rhodium.upscale.RenderScaleController;
import java.nio.file.Files;
import java.nio.file.Path;
import org.joml.Vector4f;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;

/**
 * Hardware GPU smoke tests verifying native Apple Metal execution, offscreen rendering & pixel
 * readback, compute shader dispatch, MetalFX spatial upscaling, and ProMotion 120 Hz pacing.
 */
class MetalGpuSmokeTest {
    @Test
    void metal4ContextFallsBackWhenDeviceDoesNotSupportMetal4() throws Exception {
        Assumptions.assumeTrue(MetalBackend.unsupportedReason() == null, "Requires macOS on Apple Silicon");
        MetalNative.load();
        long baseline;
        try {
            baseline = MetalNative.contextCreate(MetalConst.API_METAL_3);
        } catch (IllegalStateException e) {
            Assumptions.assumeFalse(e.getMessage().contains("MTLCreateSystemDefaultDevice() returned nil"), e.getMessage());
            throw e;
        }
        long baselineCaps;
        try {
            baselineCaps = MetalNative.contextLimits(baseline)[5];
        } finally {
            MetalNative.contextDestroy(baseline);
        }
        boolean supportsMetal4 = (baselineCaps & (1L << 4)) != 0;
        assertEquals(0, baselineCaps & (1L << 3), "Metal 3 mode must not activate Metal 4");

        for (int mode : new int[] { MetalConst.API_AUTO, MetalConst.API_METAL_4 }) {
            long ctx = MetalNative.contextCreate(mode);
            try {
                long caps = MetalNative.contextLimits(ctx)[5];
                assertEquals(supportsMetal4, (caps & (1L << 4)) != 0, "Metal 4 support must not depend on mode");
                if (!supportsMetal4) {
                    assertEquals(0, caps & (1L << 3), "Unsupported devices must fall back to Metal 3");
                }
            } finally {
                MetalNative.contextDestroy(ctx);
            }
        }
    }

    @Test
    void offscreenRenderComputeAndMetalFxWorkOnAppleSilicon() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");
        MetalNative.load();
        runCoreSmokeSuite(MetalConst.API_AUTO);
        runCoreSmokeSuite(MetalConst.API_METAL_3);
    }

    private void runCoreSmokeSuite(int apiMode) throws Exception {
        long ctx = MetalNative.contextCreate(apiMode);
        try (MetalDevice device = new MetalDevice(ctx, true)) {
            assertTrue(device.appleGpuFamily() >= 7, "Expected Apple Silicon GPU family >= 7");
            assertTrue(device.hasUnifiedMemory(), "Expected Apple Silicon UMA");
            if (apiMode == MetalConst.API_METAL_3) {
                assertFalse(device.isMetal4Active(), "API_METAL_3 must run on Metal 3.2 path");
            } else if (device.supportsMetal4()) {
                assertTrue(device.isMetal4Active(), "API_AUTO should activate Metal 4 on macOS 26+");
                assertTrue(device.hasResidencySet(), "Metal 4 path must have active MTLResidencySet");
            }
            System.out.printf("Rhodium Core GPU Smoke Test Device: %s (%s, Apple%d, Residency=%d, MetalFX=%s)%n",
                device.getDeviceInfo().name(), device.metalVersionLabel(), device.appleGpuFamily(),
                device.residencyAllocationCount(), device.supportsMetalFX());

            // 1. Offscreen render pass with a fullscreen solid color shader + pixel readback
            String vertMsl = """
                #include <metal_stdlib>
                using namespace metal;
                struct VSOut { float4 pos [[position]]; };
                vertex VSOut vs_main(uint vid [[vertex_id]]) {
                    float2 p[3] = { float2(-1.0, -1.0), float2(3.0, -1.0), float2(-1.0, 3.0) };
                    VSOut o;
                    o.pos = float4(p[vid], 0.0, 1.0);
                    return o;
                }
                """;
            String fragMsl = """
                #include <metal_stdlib>
                using namespace metal;
                fragment float4 fs_main() {
                    return float4(0.25, 0.5, 1.0, 1.0);
                }
                """;

            int w = 64, h = 64;
            MetalTexture rt = device.createExtendedTexture(
                "smoke_rt", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalRenderPipeline pso = MetalRenderPipeline.compileFromMsl(
                device, "smoke_solid", vertMsl, "vs_main", fragMsl, "fs_main",
                new int[] { MetalConst.FMT_RGBA8_UNORM }, MetalConst.FMT_INVALID,
                false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE, MetalConst.MATH_RELAXED
            );
            MetalBuffer readback = (MetalBuffer) device.createBuffer(() -> "readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) w * h * 4L);

            var encoder = device.encoder();
            long pass = MetalNative.passBegin(
                encoder.frame(),
                new long[] { rt.handle() }, new int[] { 0 }, new int[] { MetalConst.LOAD_CLEAR },
                new float[] { 0f, 0f, 0f, 1f },
                0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, w, h
            );
            MetalNative.passSetPipeline(pass, pso.psoHandle(), pso.depthStateHandle(), MetalConst.CULL_NONE, true, false, 0f, 0f, false);
            MetalNative.passSetViewport(pass, 0, 0, w, h, 0.0, 1.0);
            MetalNative.passSetScissor(pass, 0, 0, w, h);
            MetalNative.passDraw(pass, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
            MetalNative.passEnd(pass);

            encoder.copyTextureToBuffer(rt, readback, 0L, 0, 0, 0, w, h);
            encoder.waitForGpuIdle();

            long addr = readback.contentsAddress();
            int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr));
            int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + 1));
            int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + 2));
            int a = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + 3));
            assertEquals(64, r, 2, "Red channel mismatch");
            assertEquals(128, g, 2, "Green channel mismatch");
            assertEquals(255, b, 2, "Blue channel mismatch");
            assertEquals(255, a, 2, "Alpha channel mismatch");

            // 1b. Partial scissor-region clear (used by Minecraft 26.4 GUI item atlas)
            MetalNative.clearRegion(encoder.frame(), rt.handle(), 0L, 0, 16, 16, 16, 16, 1.0f, 0.0f, 0.0f, 1.0f, 1.0f);
            encoder.copyTextureToBuffer(rt, readback, 0L, 0, 0, 0, w, h);
            encoder.waitForGpuIdle();
            // Pixel (0,0) outside cleared rect must stay (64, 128, 255)
            assertEquals(64, Byte.toUnsignedInt(MemoryUtil.memGetByte(addr)), 2, "Outside pixel modified by clearRegion");
            // Pixel (20,20) inside cleared rect must now be red (255, 0, 0)
            long inside = addr + (20L * w + 20L) * 4L;
            assertEquals(255, Byte.toUnsignedInt(MemoryUtil.memGetByte(inside)), 2, "Inside clearRegion red mismatch");
            assertEquals(0, Byte.toUnsignedInt(MemoryUtil.memGetByte(inside + 1)), 2, "Inside clearRegion green mismatch");
            assertEquals(0, Byte.toUnsignedInt(MemoryUtil.memGetByte(inside + 2)), 2, "Inside clearRegion blue mismatch");

            // 2. Native Metal Compute Shader test
            String computeMsl = """
                #include <metal_stdlib>
                using namespace metal;
                kernel void cs_fill(device uint *outBuf [[buffer(0)]], uint gid [[thread_position_in_grid]]) {
                    outBuf[gid] = gid * 3u + 7u;
                }
                """;
            MetalComputePipeline compute = MetalComputePipeline.compileMsl(
                device, "smoke_compute", computeMsl, "cs_fill", MetalConst.MATH_RELAXED, 16, 1, 1
            );
            MetalBuffer computeBuf = (MetalBuffer) device.createBuffer(() -> "compute_out", GpuBuffer.USAGE_MAP_READ, 64L * 4L);
            encoder.dispatchCompute(compute, 4, 1, 1, new long[] { computeBuf.handle() }, new long[] { 0L }, null, null);
            encoder.waitForGpuIdle();

            for (int i = 0; i < 64; i++) {
                int val = MemoryUtil.memGetInt(computeBuf.contentsAddress() + (long) i * 4L);
                assertEquals(i * 3 + 7, val, "Compute output mismatch at index " + i);
            }

            // 3. MetalFX Spatial & Temporal Upscaling tests (64x64 -> 128x128)
            if (device.supportsMetalFX()) {
                MetalTexture upscaled = device.createExtendedTexture(
                    "smoke_mfx_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 128, 128, 1, 1,
                    MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_STORAGE
                );
                boolean encoded = encoder.encodeMetalFxSpatial(rt, upscaled, MetalConst.MFX_COLOR_PERCEPTUAL);
                assertTrue(encoded, "MetalFX spatial encode should succeed on Apple Silicon");
                MetalBuffer mfxReadback = (MetalBuffer) device.createBuffer(() -> "mfx_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 128L * 128L * 4L);
                encoder.copyTextureToBuffer(upscaled, mfxReadback, 0L, 0, 0, 0, 128, 128);
                encoder.waitForGpuIdle();
                // Sample (96, 96) -> input (48, 48), safely away from the (16..31, 16..31) red clearRegion square.
                long sampleOff = (96L * 128L + 96L) * 4L;
                int ur = Byte.toUnsignedInt(MemoryUtil.memGetByte(mfxReadback.contentsAddress() + sampleOff));
                int ub = Byte.toUnsignedInt(MemoryUtil.memGetByte(mfxReadback.contentsAddress() + sampleOff + 2L));
                assertTrue(ur >= 50 && ur <= 80, "Expected upscaled red near 64, got " + ur);
                assertTrue(ub >= 240, "Expected upscaled blue near 255, got " + ub);

                if (device.supportsMetalFxTemporal()) {
                    MetalTexture depth = device.createExtendedTexture(
                        "smoke_mfx_depth", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, w, h, 1, 1,
                        MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
                    );
                    MetalTexture motion = device.createExtendedTexture(
                        "smoke_mfx_motion", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RG16_FLOAT, w, h, 1, 1,
                        MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
                    );
                    MetalTexture reactive = device.createExtendedTexture(
                        "smoke_mfx_reactive", GpuFormat.R8_UNORM, MetalConst.FMT_R8_UNORM, w, h, 1, 1,
                        MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
                    );
                    MetalNative.clearTexture(encoder.frame(), depth.handle(), 0, 0, 0f, 0f, 0f, 0f, 0.5, true);
                    MetalNative.clearTexture(encoder.frame(), motion.handle(), 0, 0, 0f, 0f, 0f, 0f, 0.0, false);
                    MetalNative.clearTexture(encoder.frame(), reactive.handle(), 0, 0, 0f, 0f, 0f, 0f, 0.0, false);

                    boolean tOk1 = encoder.encodeMetalFxTemporal(rt, depth, motion, reactive, upscaled, 0f, 0f, false, true);
                    assertTrue(tOk1, "MetalFX temporal encode (frame 1 reset) should succeed");
                    encoder.submit();
                    boolean tOk2 = encoder.encodeMetalFxTemporal(rt, depth, motion, reactive, upscaled, 0f, 0f, false, false);
                    assertTrue(tOk2, "MetalFX temporal encode (frame 2 accumulate) should succeed");
                    encoder.copyTextureToBuffer(upscaled, mfxReadback, 0L, 0, 0, 0, 128, 128);
                    encoder.waitForGpuIdle();
                    int tr = Byte.toUnsignedInt(MemoryUtil.memGetByte(mfxReadback.contentsAddress() + sampleOff));
                    int tb = Byte.toUnsignedInt(MemoryUtil.memGetByte(mfxReadback.contentsAddress() + sampleOff + 2L));
                    assertTrue(tr >= 45 && tr <= 85, "Expected temporal upscaled red near 64, got " + tr);
                    assertTrue(tb >= 235, "Expected temporal upscaled blue near 255, got " + tb);
                    reactive.close();
                    motion.close();
                    depth.close();
                }
                mfxReadback.close();
                upscaled.close();
            }

            computeBuf.close();
            compute.close();
            readback.close();
            pso.close();
            rt.close();

            // 4. TextureView reference-counting lifecycle: closing parent GpuTexture must keep
            //    its native MTLTexture alive across submits until all open views are closed.
            MetalTexture parentTex = device.createExtendedTexture(
                "lifecycle_tex", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 16, 16, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalTextureView liveView = (MetalTextureView) device.createTextureView(parentTex, 0, 1);
            parentTex.close();
            assertTrue(parentTex.isClosed());
            assertFalse(liveView.isClosed());
            encoder.submit();
            encoder.waitForGpuIdle();
            assertNotEquals(0L, liveView.handle(), "Live TextureView must keep underlying MTLTexture alive across submits");
            liveView.close();
            assertTrue(liveView.isClosed());
            encoder.submit();
            encoder.waitForGpuIdle();
            assertThrows(IllegalStateException.class, parentTex::handle, "Underlying MTLTexture should be released once last view closes");

            // 5. Texel buffer (RGBA32_UINT + R8_SINT) + multi-draw indexed indirect (MC 26.4 chunk terrain path)
            MetalBuffer texelBuf = (MetalBuffer) device.createBuffer(() -> "texel_u32", GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, 64L);
            MemoryUtil.memPutInt(texelBuf.contentsAddress(), 255);      // r
            MemoryUtil.memPutInt(texelBuf.contentsAddress() + 4, 128);  // g
            MemoryUtil.memPutInt(texelBuf.contentsAddress() + 8, 64);   // b
            MemoryUtil.memPutInt(texelBuf.contentsAddress() + 12, 255); // a
            long u32View = device.acquireTexelBufferView(texelBuf, 0L, 64L, MetalConst.FMT_RGBA32_UINT);
            assertNotEquals(0L, u32View);

            MetalBuffer cloudBuf = (MetalBuffer) device.createBuffer(() -> "cloud_r8s", GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, 32L);
            MemoryUtil.memPutByte(cloudBuf.contentsAddress(), (byte) 42);
            long r8sView = device.acquireTexelBufferView(cloudBuf, 0L, 32L, MetalConst.FMT_R8_SINT);
            assertNotEquals(0L, r8sView);

            String indVertMsl = """
                #include <metal_stdlib>
                using namespace metal;
                struct VSOut { float4 pos [[position]]; float4 col; };
                vertex VSOut vs_ind(
                    uint vid [[vertex_id]],
                    texture_buffer<uint, access::read> tb [[texture(0)]]
                ) {
                    // Draw 0 uses vertices 0..2 (left half), Draw 1 uses vertices 3..5 (right half)
                    float2 pts[6] = {
                        float2(-1.0, -1.0), float2(0.0, -1.0), float2(-1.0, 1.0),
                        float2(0.0, -1.0),  float2(1.0, -1.0), float2(1.0, 1.0)
                    };
                    uint4 c = tb.read(0u);
                    VSOut o;
                    o.pos = float4(pts[vid], 0.0, 1.0);
                    o.col = float4(c) / 255.0;
                    return o;
                }
                """;
            String indFragMsl = """
                #include <metal_stdlib>
                using namespace metal;
                struct VSOut { float4 pos [[position]]; float4 col; };
                fragment float4 fs_ind(VSOut in [[stage_in]]) { return in.col; }
                """;
            MetalRenderPipeline indPso = MetalRenderPipeline.compileFromMsl(
                device, "smoke_indirect", indVertMsl, "vs_ind", indFragMsl, "fs_ind",
                new int[] { MetalConst.FMT_RGBA8_UNORM }, MetalConst.FMT_INVALID,
                false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE, MetalConst.MATH_RELAXED
            );
            MetalTexture indRt = device.createExtendedTexture(
                "smoke_ind_rt", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 32, 32, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_SAMPLE
            );
            MetalBuffer idxBuf = (MetalBuffer) device.createBuffer(() -> "ind_idx", GpuBuffer.USAGE_INDEX, 24L);
            for (int i = 0; i < 6; i++) {
                MemoryUtil.memPutInt(idxBuf.contentsAddress() + i * 4L, i);
            }
            // Two VkDrawIndexedIndirectCommand / MTLDrawIndexedPrimitivesIndirectArguments structs (20 bytes each)
            MetalBuffer cmdBuf = (MetalBuffer) device.createBuffer(() -> "ind_cmd", GpuBuffer.USAGE_INDIRECT_PARAMETERS, 40L);
            long ca = cmdBuf.contentsAddress();
            // Draw 0: indexCount=3, instanceCount=1, indexStart=0, baseVertex=0, baseInstance=0
            MemoryUtil.memPutInt(ca + 0, 3); MemoryUtil.memPutInt(ca + 4, 1); MemoryUtil.memPutInt(ca + 8, 0);
            MemoryUtil.memPutInt(ca + 12, 0); MemoryUtil.memPutInt(ca + 16, 0);
            // Draw 1: indexCount=3, instanceCount=1, indexStart=3, baseVertex=0, baseInstance=0
            MemoryUtil.memPutInt(ca + 20, 3); MemoryUtil.memPutInt(ca + 24, 1); MemoryUtil.memPutInt(ca + 28, 3);
            MemoryUtil.memPutInt(ca + 32, 0); MemoryUtil.memPutInt(ca + 36, 0);

            long indPass = MetalNative.passBegin(
                encoder.frame(),
                new long[] { indRt.handle() }, new int[] { 0 }, new int[] { MetalConst.LOAD_CLEAR },
                new float[] { 0f, 0f, 0f, 1f },
                0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, 32, 32
            );
            MetalNative.passSetPipeline(indPass, indPso.psoHandle(), indPso.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passBindTexture(indPass, MetalConst.STAGE_VERTEX, 0, u32View);
            MetalNative.passDrawIndexedIndirect(indPass, MetalConst.PRIM_TRIANGLE, MetalConst.INDEX_UINT32, idxBuf.handle(), 0L, cmdBuf.handle(), 0L, 2, 20);
            MetalNative.passEnd(indPass);

            MetalBuffer indRb = (MetalBuffer) device.createBuffer(() -> "ind_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 32L * 32L * 4L);
            encoder.copyTextureToBuffer(indRt, indRb, 0L, 0, 0, 0, 32, 32);
            encoder.waitForGpuIdle();

            // Check pixel inside draw 0 (bottom-left: x=2, y=30) and draw 1 (bottom-right: x=30, y=30)
            long p0 = indRb.contentsAddress() + (30L * 32L + 2L) * 4L;
            long p1 = indRb.contentsAddress() + (30L * 32L + 30L) * 4L;
            assertEquals(255, Byte.toUnsignedInt(MemoryUtil.memGetByte(p0)), 2, "Indirect draw 0 red mismatch");
            assertEquals(128, Byte.toUnsignedInt(MemoryUtil.memGetByte(p0 + 1)), 2, "Indirect draw 0 green mismatch");
            assertEquals(255, Byte.toUnsignedInt(MemoryUtil.memGetByte(p1)), 2, "Indirect draw 1 red mismatch");
            assertEquals(64, Byte.toUnsignedInt(MemoryUtil.memGetByte(p1 + 2)), 2, "Indirect draw 1 blue mismatch");

            indRb.close();
            cmdBuf.close();
            idxBuf.close();
            indRt.close();
            indPso.close();
            cloudBuf.close();
            texelBuf.close();
        }
    }

    @Test
    void framePacerAndDynamicResolutionBehavePredictably() {
        FramePacer pacer = new FramePacer();
        pacer.configureDisplay(1.0 / 120.0, 1.0 / 24.0, 1.0 / 240.0);
        assertEquals(120.0, pacer.targetFps(), 0.01);
        assertTrue(pacer.presentMinDuration(true) > 0.007 && pacer.presentMinDuration(true) < 0.0085);
        assertEquals(0.0, pacer.presentMinDuration(false));

        RenderScaleController scale = new RenderScaleController();
        scale.setMode(RenderScaleController.Mode.AUTO_DYNAMIC);
        scale.setTargetFps(120.0); // 8.33 ms budget
        assertEquals(1.0f, scale.currentScale(), 0.001f);

        boolean steppedDown = false;
        for (int i = 0; i < 40; i++) {
            if (scale.update(12.5)) steppedDown = true;
        }
        assertTrue(steppedDown, "Dynamic resolution should step down when consistently over 8.33ms budget");
        assertTrue(scale.currentScale() < 1.0f);

        // With 2x Frame Generation targeting 120 FPS (16.67 ms real budget), 12.5 ms stays comfortably within budget!
        RenderScaleController fgScale = new RenderScaleController();
        fgScale.setMode(RenderScaleController.Mode.AUTO_DYNAMIC);
        fgScale.setTargetFps(120.0);
        fgScale.setFrameGenMultiplier(2);
        boolean fgSteppedDown = false;
        for (int i = 0; i < 40; i++) {
            if (fgScale.update(12.5)) fgSteppedDown = true;
        }
        assertFalse(fgSteppedDown, "With 2x FrameGen targeting 120 FPS, 12.5 ms real frame time must not downscale");

        pacer.setPacingMode(FramePacer.PacingMode.LOW_LATENCY);
        assertEquals(0.0, pacer.presentMinDuration(true));
        pacer.setPacingMode(FramePacer.PacingMode.PROMOTION_AUTO);
        assertTrue(pacer.presentMinDuration(true) > 0.007);
    }

    @Test
    void rhodiumCoreConfigPersistsAndRestoresCleanly(@TempDir Path tempDir) {
        RhodiumCoreConfig cfg = new RhodiumCoreConfig();
        cfg.setMetalApiMode(RhodiumCoreConfig.MetalApiMode.METAL_4);
        cfg.setFramePacingMode(FramePacer.PacingMode.LOW_LATENCY);
        cfg.setFramesInFlight(3);
        cfg.setShowF3Overlay(false);
        cfg.setBinaryArchiveCache(false);
        cfg.save(tempDir);

        RhodiumCoreConfig loaded = RhodiumCoreConfig.load(tempDir);
        assertEquals(RhodiumCoreConfig.MetalApiMode.METAL_4, loaded.metalApiMode());
        assertEquals(FramePacer.PacingMode.LOW_LATENCY, loaded.framePacingMode());
        assertEquals(3, loaded.framesInFlight());
        assertFalse(loaded.showF3Overlay());
        assertFalse(loaded.binaryArchiveCache());
    }

    @Test
    void binaryArchivePersistenceAndHardwareMetalFxFrameGenWorkOnAppleSilicon(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");
        MetalNative.load();
        runArchiveAndFrameGenSuite(tempDir.resolve("auto"), MetalConst.API_AUTO);
        runArchiveAndFrameGenSuite(tempDir.resolve("metal3"), MetalConst.API_METAL_3);
    }

    private void runArchiveAndFrameGenSuite(Path tempDir, int apiMode) throws Exception {
        Files.createDirectories(tempDir);
        Path archiveFile = tempDir.resolve("rhodium-test-archive.metallib");
        String msl = """
            #include <metal_stdlib>
            using namespace metal;
            struct Out { float4 pos [[position]]; };
            vertex Out vs_main(uint vid [[vertex_id]]) {
                float2 uv = float2((vid << 1) & 2, vid & 2);
                Out o;
                o.pos = float4(uv * 2.0f - 1.0f, 0.0f, 1.0f);
                return o;
            }
            fragment float4 fs_main() {
                return float4(0.25f, 0.75f, 1.0f, 1.0f);
            }
            """;

        // Session 1: compile PSO and persist binary archive to disk.
        long ctx1 = MetalNative.contextCreate(apiMode);
        try (MetalDevice dev1 = new MetalDevice(ctx1, true)) {
            assertTrue(dev1.openBinaryArchive(archiveFile), "Should open new binary archive");
            MetalRenderPipeline pso1 = MetalRenderPipeline.compileFromMsl(
                dev1, "rhodium_binarch_test", msl, "vs_main", msl, "fs_main",
                new int[] { MetalConst.FMT_RGBA8_UNORM }, MetalConst.FMT_INVALID,
                false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE, MetalConst.MATH_FAST
            );
            assertTrue(dev1.saveBinaryArchive(), "Should serialize binary archive");
            pso1.close();
        }
        assertTrue(Files.isRegularFile(archiveFile) && Files.size(archiveFile) > 0,
            "Serialized binary archive must exist and be non-empty");

        // Session 2: reload archive on fresh device, hit binary archive fast path, AND test hardware FrameGen!
        long ctx2 = MetalNative.contextCreate(apiMode);
        try (MetalDevice dev2 = new MetalDevice(ctx2, true)) {
            assertTrue(dev2.openBinaryArchive(archiveFile), "Should reload existing MTLBinaryArchive");
            MetalRenderPipeline pso2 = MetalRenderPipeline.compileFromMsl(
                dev2, "rhodium_binarch_test", msl, "vs_main", msl, "fs_main",
                new int[] { MetalConst.FMT_RGBA8_UNORM }, MetalConst.FMT_INVALID,
                false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE, MetalConst.MATH_FAST
            );
            pso2.close();

            if (dev2.supportsMetalFxFrameGen()) {
                int w = 128, h = 128;
                int colorUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_STORAGE;
                MetalTexture prevCol = dev2.createExtendedTexture("fg_prev", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1, MetalConst.TEX_2D, colorUsage);
                MetalTexture currCol = dev2.createExtendedTexture("fg_curr", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1, MetalConst.TEX_2D, colorUsage);
                MetalTexture outCol = dev2.createExtendedTexture("fg_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1, MetalConst.TEX_2D, colorUsage);
                MetalTexture depthTex = dev2.createExtendedTexture("fg_depth", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
                MetalTexture motionTex = dev2.createExtendedTexture("fg_motion", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RG16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
                MetalBuffer rb = (MetalBuffer) dev2.createBuffer(() -> "fg_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) w * h * 4L);

                MetalCommandEncoder enc = dev2.encoder();
                enc.clearColorTexture(prevCol, new Vector4f(0.2f, 0.4f, 0.8f, 1.0f));
                enc.clearColorTexture(currCol, new Vector4f(0.8f, 0.4f, 0.2f, 1.0f));
                enc.clearColorTexture(motionTex, new Vector4f(0.0f, 0.0f, 0.0f, 0.0f));
                enc.clearDepthTexture(depthTex, 0.5);

                boolean ok1 = enc.encodeMetalFxFrameGen(
                    currCol, prevCol, depthTex, motionTex, outCol,
                    1.0f / 60.0f, 0.05f, 256.0f, 70.0f, 1.0f, false, true
                );
                assertTrue(ok1, "Hardware MTLFXFrameInterpolator first encode should succeed");
                boolean ok2 = enc.encodeMetalFxFrameGen(
                    currCol, prevCol, depthTex, motionTex, outCol,
                    1.0f / 60.0f, 0.05f, 256.0f, 70.0f, 1.0f, false, false
                );
                assertTrue(ok2, "Hardware MTLFXFrameInterpolator steady-state encode should succeed");

                // Also verify hardware uiTexture decompositing (world color + composited HUD texture -> sharp HUD over interpolated world)
                MetalTexture uiCompTex = dev2.createExtendedTexture("fg_ui", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
                enc.clearColorTexture(uiCompTex, new Vector4f(0.1f, 0.95f, 0.2f, 1.0f));
                boolean okUi1 = enc.encodeMetalFxFrameGen(
                    currCol, prevCol, depthTex, motionTex, outCol, uiCompTex, true,
                    1.0f / 60.0f, 0.05f, 256.0f, 70.0f, 1.0f, false, true
                );
                boolean okUi2 = enc.encodeMetalFxFrameGen(
                    currCol, prevCol, depthTex, motionTex, outCol, uiCompTex, true,
                    1.0f / 60.0f, 0.05f, 256.0f, 70.0f, 1.0f, false, false
                );
                assertTrue(okUi1 && okUi2, "Hardware MTLFXFrameInterpolator uiTextureComposited encode should succeed");

                enc.copyTextureToBuffer(outCol, rb, 0L, 0, 0, 0, w, h);
                enc.waitForGpuIdle();
                long center = rb.contentsAddress() + ((h / 2L) * w + (w / 2L)) * 4L;
                int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(center));
                int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(center + 1));
                int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(center + 2));
                System.out.println("Hardware MTLFXFrameInterpolator + uiTexture center pixel: RGB=(" + r + "," + g + "," + b + ")");
                assertTrue(g > 180, "Composited green UI overlay must remain crisp on top of interpolated world, got G=" + g);

                uiCompTex.close();
                rb.close();
                motionTex.close();
                depthTex.close();
                outCol.close();
                currCol.close();
                prevCol.close();
            }
        }
    }

    @Test
    void hardwareRayTracingAndMetalFxDenoiserWorkOnAppleSilicon() throws Exception {
        Assumptions.assumeTrue(MetalBackend.hasHardwareMetalDevice(), "Requires Apple Silicon Metal GPU (MTLGPUFamilyApple7+)");
        MetalNative.load();
        runHardwareRayTracingSuite(MetalConst.API_AUTO);
        runHardwareRayTracingSuite(MetalConst.API_METAL_3);
    }

    private void runHardwareRayTracingSuite(int apiMode) {
        long ctx = MetalNative.contextCreate(apiMode);
        try (MetalDevice device = new MetalDevice(ctx, true)) {
            if (!device.supportsRaytracing()) {
                return;
            }
            MetalCommandEncoder enc = device.encoder();

            // 1. Build a 2-triangle quad centered at z = -5.0 in object space, then translate by (0, 0, -2.0) in TLAS -> z = -7.0!
            float[] verts = new float[] {
                -2.0f, -2.0f, -5.0f,
                 2.0f, -2.0f, -5.0f,
                 2.0f,  2.0f, -5.0f,
                -2.0f,  2.0f, -5.0f
            };
            short[] indices = new short[] { 0, 1, 2, 0, 2, 3 };

            MetalBuffer vbuf = (MetalBuffer) device.createBuffer(() -> "rt_quad_vbuf", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE, verts.length * 4L);
            MetalBuffer ibuf = (MetalBuffer) device.createBuffer(() -> "rt_quad_ibuf", GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_MAP_WRITE, indices.length * 2L);
            assertNotEquals(0L, vbuf.gpuAddress(), "MetalBuffer must expose a valid 64-bit GPU address for RT");
            for (int i = 0; i < verts.length; i++) {
                MemoryUtil.memPutFloat(vbuf.contentsAddress() + i * 4L, verts[i]);
            }
            for (int i = 0; i < indices.length; i++) {
                MemoryUtil.memPutShort(ibuf.contentsAddress() + i * 2L, indices[i]);
            }

            long blas = enc.buildBlas(vbuf, 0L, 12, MetalConst.RT_FMT_FLOAT3, ibuf, 0L, MetalConst.INDEX_UINT16, 2, true);
            assertNotEquals(0L, blas, "Hardware BLAS build must succeed on " + device.metalVersionLabel());

            float[] transform = new float[] {
                1.0f, 0.0f, 0.0f,   // col 0
                0.0f, 1.0f, 0.0f,   // col 1
                0.0f, 0.0f, 1.0f,   // col 2
                0.0f, 0.0f, -2.0f   // col 3 (translation -> z = -7.0)
            };
            long tlas = enc.buildTlas(new long[] { blas }, transform, new int[] { 0xFF }, new int[] { 42 }, 1);
            assertNotEquals(0L, tlas, "Hardware TLAS build must succeed on " + device.metalVersionLabel());

            // 2. Compile & dispatch an inline Metal Hardware Ray Tracing compute kernel!
            String rtMsl = """
                #include <metal_stdlib>
                #include <metal_raytracing>
                using namespace metal;
                using namespace metal::raytracing;

                kernel void rt_trace_main(
                    instance_acceleration_structure tlas [[buffer(0)]],
                    texture2d<float, access::write> outColor [[texture(0)]],
                    texture2d<float, access::write> outHitDist [[texture(1)]],
                    uint2 gid [[thread_position_in_grid]]
                ) {
                    if (gid.x >= outColor.get_width() || gid.y >= outColor.get_height()) return;
                    float2 uv = (float2(gid) + 0.5) / float2(outColor.get_width(), outColor.get_height());
                    float2 ndc = uv * 2.0 - 1.0;
                    ray r;
                    r.origin = float3(ndc.x * 4.0, ndc.y * 4.0, 0.0);
                    r.direction = float3(0.0, 0.0, -1.0);
                    r.min_distance = 0.01;
                    r.max_distance = 100.0;

                    intersector<triangle_data, instancing> inter;
                    inter.assume_geometry_type(geometry_type::triangle);
                    auto res = inter.intersect(r, tlas, 0xFF);
                    if (res.type == intersection_type::triangle) {
                        float distNorm = clamp(res.distance / 10.0, 0.0, 1.0); // expected 7.0 / 10.0 = 0.7
                        float idOk = (res.user_instance_id == 42u) ? 1.0 : 0.0;
                        outColor.write(float4(distNorm, idOk, 0.25, 1.0), gid);
                        outHitDist.write(float4(res.distance, 0.0, 0.0, 1.0), gid);
                    } else {
                        outColor.write(float4(0.05, 0.1, 0.85, 1.0), gid);
                        outHitDist.write(float4(100.0, 0.0, 0.0, 1.0), gid);
                    }
                }
                """;

            int w = 64, h = 64;
            int outUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_STORAGE | MetalConst.TEX_USAGE_RENDER_TARGET;
            MetalTexture rtColor = device.createExtendedTexture("rt_color", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
            MetalTexture rtHitDist = device.createExtendedTexture("rt_hitdist", GpuFormat.RGBA8_UNORM, MetalConst.FMT_R16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
            MetalTexture rtColor8 = device.createExtendedTexture("rt_color8", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
            MetalComputePipeline rtPso = MetalComputePipeline.compileMsl(device, "rt_smoke_pso", rtMsl, "rt_trace_main", MetalConst.MATH_FAST, 8, 8, 1);

            enc.dispatchRayTracingCompute(
                rtPso,
                (w + 7) / 8, (h + 7) / 8, 1,
                tlas, 0,
                new long[] { blas },
                null, null,
                new long[] { rtColor8.handle(), rtHitDist.handle() },
                null
            );

            MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "rt_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) w * h * 4L);
            enc.copyTextureToBuffer(rtColor8, rb, 0L, 0, 0, 0, w, h);
            enc.waitForGpuIdle();

            // Center pixel (32, 32) -> ray origin (0, 0, 0) hits translated quad at z = -7.0 with user_instance_id = 42!
            long centerOff = ((32L * w) + 32L) * 4L;
            int hitR = Byte.toUnsignedInt(MemoryUtil.memGetByte(rb.contentsAddress() + centerOff));
            int hitG = Byte.toUnsignedInt(MemoryUtil.memGetByte(rb.contentsAddress() + centerOff + 1L));
            int hitB = Byte.toUnsignedInt(MemoryUtil.memGetByte(rb.contentsAddress() + centerOff + 2L));
            // Corner pixel (0, 0) -> ray origin (-4, -4, 0) misses [-2, 2] quad -> deep sky blue!
            int missR = Byte.toUnsignedInt(MemoryUtil.memGetByte(rb.contentsAddress()));
            int missB = Byte.toUnsignedInt(MemoryUtil.memGetByte(rb.contentsAddress() + 2L));

            System.out.printf("Hardware RT [%s]: center hit RGB=(%d,%d,%d) [dist=%.2f, idOk=%d], corner miss RGB=(%d,*,%d)%n",
                device.metalVersionLabel(), hitR, hitG, hitB, (hitR / 255.0f) * 10.0f, hitG > 240 ? 1 : 0, missR, missB);

            assertTrue(Math.abs(hitR - Math.round(0.7f * 255.0f)) <= 3, "Expected exact ray hit distance 7.0 (R~179), got R=" + hitR);
            assertTrue(hitG > 245, "Expected exact user_instance_id == 42 (G=255), got G=" + hitG);
            assertTrue(missB > 200 && missR < 30, "Expected corner ray miss sky blue, got R=" + missR + " B=" + missB);

            // 3. Also verify Apple's Hardware Ray-Tracing Denoiser + Temporal Upscaler (MTL4FXTemporalDenoisedScaler)!
            if (device.supportsMetalFxDenoiser()) {
                int outW = 128, outH = 128;
                MetalTexture depthTex = device.createExtendedTexture("dn_depth", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET);
                MetalTexture motionTex = device.createExtendedTexture("dn_motion", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RG16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
                MetalTexture diffTex = device.createExtendedTexture("dn_diff", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
                MetalTexture specTex = device.createExtendedTexture("dn_spec", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
                MetalTexture normTex = device.createExtendedTexture("dn_norm", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
                MetalTexture roughTex = device.createExtendedTexture("dn_rough", GpuFormat.RGBA8_UNORM, MetalConst.FMT_R16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, outUsage);
                MetalTexture dnOut = device.createExtendedTexture("dn_out", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, outW, outH, 1, 1, MetalConst.TEX_2D, outUsage);

                enc.dispatchRayTracingCompute(
                    rtPso,
                    (w + 7) / 8, (h + 7) / 8, 1,
                    tlas, 0,
                    new long[] { blas },
                    null, null,
                    new long[] { rtColor.handle(), rtHitDist.handle() },
                    null
                );
                enc.clearDepthTexture(depthTex, 0.5);
                enc.clearColorTexture(motionTex, new Vector4f(0.0f, 0.0f, 0.0f, 0.0f));
                enc.clearColorTexture(diffTex, new Vector4f(0.8f, 0.8f, 0.8f, 1.0f));
                enc.clearColorTexture(specTex, new Vector4f(0.04f, 0.04f, 0.04f, 1.0f));
                enc.clearColorTexture(normTex, new Vector4f(0.0f, 0.0f, 1.0f, 0.0f));
                enc.clearColorTexture(roughTex, new Vector4f(0.3f, 0.0f, 0.0f, 1.0f));

                float[] identity = new float[] {
                    1, 0, 0, 0,
                    0, 1, 0, 0,
                    0, 0, 1, 0,
                    0, 0, 0, 1
                };
                boolean dnOk1 = enc.encodeMetalFxDenoised(
                    rtColor, depthTex, motionTex, diffTex, specTex, normTex, roughTex, rtHitDist, null, dnOut,
                    identity, identity, 0.0f, 0.0f, false, true
                );
                boolean dnOk2 = enc.encodeMetalFxDenoised(
                    rtColor, depthTex, motionTex, diffTex, specTex, normTex, roughTex, rtHitDist, null, dnOut,
                    identity, identity, 0.0f, 0.0f, false, false
                );
                assertTrue(dnOk1 && dnOk2, "Hardware MTLFXTemporalDenoisedScaler encode should succeed on " + device.metalVersionLabel());
                enc.waitForGpuIdle();
                System.out.printf("Hardware MetalFX RT Denoiser [%s]: 64x64 -> 128x128 PASSED%n", device.metalVersionLabel());

                dnOut.close();
                roughTex.close();
                normTex.close();
                specTex.close();
                diffTex.close();
                motionTex.close();
                depthTex.close();
            }

            rb.close();
            rtPso.close();
            rtColor8.close();
            rtHitDist.close();
            rtColor.close();
            MetalNative.release(tlas);
            MetalNative.release(blas);
            ibuf.close();
            vbuf.close();
        }
    }
}
