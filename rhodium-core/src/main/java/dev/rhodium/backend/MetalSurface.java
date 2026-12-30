package dev.rhodium.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import dev.rhodium.pacing.FramePacer;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;
import javax.imageio.ImageIO;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLMetal;
import org.lwjgl.system.MemoryUtil;

/**
 * Native {@code CAMetalLayer} swapchain attached to Minecraft 26.4's SDL3 window via
 * {@link SDLMetal#SDL_Metal_CreateView}. Integrates ProMotion 120 Hz frame pacing and background
 * drawable prefetching to minimize input-to-photon latency.
 */
public final class MetalSurface implements GpuSurfaceBackend {
    private static final Set<GpuSurface.PresentMode> SUPPORTED_MODES = EnumSet.of(
        GpuSurface.PresentMode.FIFO,
        GpuSurface.PresentMode.FIFO_RELAXED,
        GpuSurface.PresentMode.MAILBOX,
        GpuSurface.PresentMode.IMMEDIATE
    );
    private static final int VSYNC_TIMEOUT_MS = 50;

    private final MetalDevice device;
    private final long sdlMetalView;
    private final long caMetalLayer;
    private final FramePacer pacer = new FramePacer();
    private int width;
    private int height;
    private boolean vsync = true;
    private long currentDrawable;
    private boolean closed;
    public record FrameGenInput(
        MetalTexture worldColorTex,
        MetalTexture depthTex,
        MetalTexture motionTex,
        float deltaTime,
        float nearPlane,
        float farPlane,
        float fovDeg,
        float aspectRatio,
        boolean depthReversed,
        boolean reset
    ) {
        public FrameGenInput(
            MetalTexture depthTex,
            MetalTexture motionTex,
            float deltaTime,
            float nearPlane,
            float farPlane,
            float fovDeg,
            float aspectRatio,
            boolean depthReversed,
            boolean reset
        ) {
            this(null, depthTex, motionTex, deltaTime, nearPlane, farPlane, fovDeg, aspectRatio, depthReversed, reset);
        }
    }

    private int presentedFrames;
    private int interpolatedFrames;
    private volatile FrameGenInput pendingFrameGen;
    private volatile String pendingCapturePath;
    private volatile boolean frameGenActiveLastFrame;
    private MetalTexture fgPrevColor;
    private MetalTexture fgInterpOut;
    private boolean fgHasPrev;
    private boolean fgNeedsReset = true;
    private static final boolean VERIFY_FRAME = Boolean.getBoolean("rhodium.verifyFrame");
    private static final boolean BENCH_ENABLED = Boolean.getBoolean("rhodium.bench");
    private static final int BENCH_EXIT_WINDOWS = Integer.getInteger("rhodium.benchWindows", 0);
    private long benchWindowStartNs = 0L;
    private long benchLastFrameNs = 0L;
    private double[] benchFrameMs = BENCH_ENABLED ? new double[4096] : null;
    private int benchFrameCount = 0;
    private long benchGpuSumNs = 0L;
    private int benchGpuSamples = 0;
    private long benchAcquireSumNs = 0L;
    private int benchLastInterpCount = 0;
    private int benchWindowIndex = 0;

    public MetalSurface(MetalDevice device, long windowHandle) {
        this.device = device;
        this.sdlMetalView = SDLMetal.SDL_Metal_CreateView(windowHandle);
        if (this.sdlMetalView == 0L) {
            throw new IllegalStateException("SDL_Metal_CreateView failed: " + SDLError.SDL_GetError());
        }
        this.caMetalLayer = SDLMetal.SDL_Metal_GetLayer(this.sdlMetalView);
        if (this.caMetalLayer == 0L) {
            SDLMetal.SDL_Metal_DestroyView(this.sdlMetalView);
            throw new IllegalStateException("SDL_Metal_GetLayer returned NULL");
        }
        MetalNative.layerSetup(device.context(), this.caMetalLayer);
        this.pacer.setPacingMode(RhodiumCoreMod.config().framePacingMode());
        device.setActiveSurface(this);
    }

    public FramePacer framePacer() {
        return pacer;
    }

    public void setPendingFrameGenInput(FrameGenInput input) {
        this.pendingFrameGen = input;
    }

    public void captureNextFramePng(String outPath) {
        this.pendingCapturePath = outPath;
    }

    public boolean isFrameGenActive() {
        return frameGenActiveLastFrame;
    }

    public int interpolatedFramesPresented() {
        return interpolatedFrames;
    }

    @Override
    public boolean isDXGI() {
        return false;
    }

    @Override
    public void configure(GpuSurface.Configuration config) throws SurfaceException {
        this.width = Math.max(1, config.width());
        this.height = Math.max(1, config.height());
        this.vsync = config.presentMode() == GpuSurface.PresentMode.FIFO
            || config.presentMode() == GpuSurface.PresentMode.FIFO_RELAXED;
        MetalNative.layerConfigure(caMetalLayer, width, height, vsync);
        if (BENCH_ENABLED) {
            RhodiumCoreMod.LOGGER.info("Rhodium Core Bench surface configure: {}x{} mode={} vsync={}", width, height, config.presentMode(), vsync);
        }

        double[] timing = MetalNative.layerDisplayTiming();
        pacer.configureDisplay(timing[0], timing[1], timing[2]);
        device.scaleController().setDisplayDefaultTargetFps(pacer.targetFps());
    }

    @Override
    public boolean isSuboptimal() {
        return false;
    }

    @Override
    public void acquireNextTexture() throws SurfaceException {
        pacer.onFrameBegin();
        device.scaleController().update(pacer.smoothedFrameMs());
        // Lazy CAMetalDrawable acquisition: defer [CAMetalLayer nextDrawable] until blitFromTexture()
        // right before submission so drawables are held for <0.5 ms instead of an entire 10+ ms frame!
        releaseCurrentDrawable();
    }

    private long acquireDrawableNow(int timeoutMs) {
        long tAcq = BENCH_ENABLED ? System.nanoTime() : 0L;
        long d = MetalNative.layerNextDrawable(caMetalLayer, timeoutMs);
        if (BENCH_ENABLED) {
            benchAcquireSumNs += (System.nanoTime() - tAcq);
        }
        return d;
    }

    @Override
    public void blitFromTexture(CommandEncoderBackend commandEncoder, GpuTextureView textureView) {
        FrameGenInput fg = this.pendingFrameGen;
        this.pendingFrameGen = null;
        int w = Math.min(width, textureView.getWidth(0));
        int h = Math.min(height, textureView.getHeight(0));
        double minDur = pacer.presentMinDuration(vsync);
        MetalCommandEncoder enc = (MetalCommandEncoder) commandEncoder;

        boolean didInterpolate = false;
        if (fg != null && device.supportsMetalFxFrameGen()
            && textureView.texture() instanceof MetalTexture currPresented
            && fg.depthTex() != null && fg.motionTex() != null
            && !currPresented.isClosed() && !fg.depthTex().isClosed() && !fg.motionTex().isClosed()) {
            // When worldColorTex is provided (captured strictly before 2D HUD rendering), interpolate pure 3D
            // world frames and pass the final HUD-composited framebuffer via Apple's native uiTexture decompositor
            // so hotbar, crosshair, chat, and F3 stay 100% razor-sharp during camera motion!
            boolean hasSeparateWorld = fg.worldColorTex() != null && !fg.worldColorTex().isClosed()
                && fg.worldColorTex().getWidth(0) == currPresented.getWidth(0)
                && fg.worldColorTex().getHeight(0) == currPresented.getHeight(0);
            MetalTexture fgColor = hasSeparateWorld ? fg.worldColorTex() : currPresented;
            MetalTexture fgUiTex = hasSeparateWorld ? currPresented : null;
            int cw = fgColor.getWidth(0);
            int ch = fgColor.getHeight(0);
            int cFmt = fgColor.metalFormat();
            ensureFrameGenTargets(cw, ch, cFmt);

            if (fg.reset()) {
                fgNeedsReset = true;
            }
            if (fgHasPrev && !fg.reset() && fgPrevColor != null && fgInterpOut != null) {
                // Encode FrameGen + prevColor copy into the main worldCb4 BEFORE acquiring any drawable!
                boolean encoded = enc.encodeMetalFxFrameGen(
                    fgColor, fgPrevColor, fg.depthTex(), fg.motionTex(), fgInterpOut,
                    fgUiTex, hasSeparateWorld,
                    fg.deltaTime(), fg.nearPlane(), fg.farPlane(), fg.fovDeg(), fg.aspectRatio(),
                    fg.depthReversed(), fgNeedsReset
                );
                if (fgPrevColor != null) {
                    enc.copyTextureToTexture(fgColor, fgPrevColor, 0, 0, 0, 0, 0, cw, ch);
                    fgHasPrev = true;
                }
                if (encoded) {
                    fgNeedsReset = false;
                    long interpDrawable = acquireDrawableNow(vsync ? 4 : 0);
                    if (interpDrawable != 0L) {
                        double halfMinDur = minDur * 0.5;
                        enc.presentBlitRaw(interpDrawable, fgInterpOut, w, h, halfMinDur);
                        enc.submit();
                        MetalNative.release(interpDrawable);
                        minDur = halfMinDur;
                        didInterpolate = true;
                        interpolatedFrames++;
                    }
                }
            } else if (fgPrevColor != null) {
                enc.copyTextureToTexture(fgColor, fgPrevColor, 0, 0, 0, 0, 0, cw, ch);
                fgHasPrev = true;
            }
        } else {
            fgHasPrev = false;
            fgNeedsReset = true;
        }
        frameGenActiveLastFrame = didInterpolate;

        releaseCurrentDrawable();
        currentDrawable = acquireDrawableNow(vsync ? VSYNC_TIMEOUT_MS : 0);
        if (currentDrawable == 0L) {
            return;
        }

        enc.presentBlit(currentDrawable, textureView, w, h, minDur);
        presentedFrames++;
        if (BENCH_ENABLED) {
            recordBenchFrame(w, h);
        }
        if (VERIFY_FRAME && (presentedFrames == 30 || presentedFrames == 120 || presentedFrames == 240)) {
            sampleAndLogFrame(enc, textureView, w, h, presentedFrames);
        }
        String capPath = pendingCapturePath;
        if (capPath != null) {
            pendingCapturePath = null;
            dumpFullFramePng(enc, textureView, w, h, capPath);
        }
    }

    private void recordBenchFrame(int w, int h) {
        long now = System.nanoTime();
        if (benchWindowStartNs == 0L) {
            benchWindowStartNs = now;
            benchLastFrameNs = now;
            benchLastInterpCount = interpolatedFrames;
            return;
        }
        double dtMs = (now - benchLastFrameNs) / 1e6;
        benchLastFrameNs = now;
        if (dtMs > 0.05 && dtMs < 5000.0) {
            if (benchFrameCount >= benchFrameMs.length) {
                benchFrameMs = java.util.Arrays.copyOf(benchFrameMs, benchFrameMs.length * 2);
            }
            benchFrameMs[benchFrameCount++] = dtMs;
        }
        long gpuNs = device.lastGpuTimeNs();
        if (gpuNs > 0L) {
            benchGpuSumNs += gpuNs;
            benchGpuSamples++;
        }
        long elapsedNs = now - benchWindowStartNs;
        if (elapsedNs >= 4_000_000_000L && benchFrameCount > 0) {
            benchWindowIndex++;
            double sec = elapsedNs / 1e9;
            double avgFps = benchFrameCount / sec;
            double avgMs = 1000.0 / avgFps;
            java.util.Arrays.sort(benchFrameMs, 0, benchFrameCount);
            double p50Ms = benchFrameMs[benchFrameCount / 2];
            double p99Ms = benchFrameMs[Math.min(benchFrameCount - 1, (int) Math.floor(benchFrameCount * 0.99))];
            int slowCount = Math.max(1, (int) Math.ceil(benchFrameCount * 0.01));
            double slowSum = 0.0;
            for (int i = benchFrameCount - slowCount; i < benchFrameCount; i++) {
                slowSum += benchFrameMs[i];
            }
            double low1Fps = 1000.0 / (slowSum / slowCount);
            double avgGpuMs = benchGpuSamples > 0 ? (benchGpuSumNs / (benchGpuSamples * 1e6)) : 0.0;
            double avgAcqMs = benchAcquireSumNs / (benchFrameCount * 1e6);
            int fgDelta = interpolatedFrames - benchLastInterpCount;
            double effFps = (benchFrameCount + fgDelta) / sec;
            RhodiumCoreMod.LOGGER.info(String.format(
                java.util.Locale.ROOT,
                "Rhodium Core Bench #%d [%s %dx%d]: avg=%.1f FPS (%.2f ms) | 1%%low=%.1f FPS | p50=%.2f ms p99=%.2f ms | GPU=%.2f ms acq=%.2f ms | fgInterp=%d (eff=%.1f FPS) | n=%d",
                benchWindowIndex, device.metalVersionLabel(), w, h, avgFps, avgMs,
                low1Fps, p50Ms, p99Ms, avgGpuMs, avgAcqMs, fgDelta, effFps, benchFrameCount
            ));
            benchWindowStartNs = now;
            benchFrameCount = 0;
            benchGpuSumNs = 0L;
            benchGpuSamples = 0;
            benchAcquireSumNs = 0L;
            benchLastInterpCount = interpolatedFrames;
            if (BENCH_EXIT_WINDOWS > 0 && benchWindowIndex >= BENCH_EXIT_WINDOWS) {
                RhodiumCoreMod.LOGGER.info("Rhodium Core Bench completed {} windows; exiting cleanly.", benchWindowIndex);
                Runtime.getRuntime().halt(0);
            }
        }
    }

    private void ensureFrameGenTargets(int w, int h, int metalFmt) {
        if (fgPrevColor != null && fgInterpOut != null
            && fgPrevColor.getWidth(0) == w && fgPrevColor.getHeight(0) == h
            && fgPrevColor.metalFormat() == metalFmt) {
            return;
        }
        closeFrameGenTargets();
        int usage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_STORAGE;
        fgPrevColor = device.createExtendedTexture(
            "rhodium_fg_prev_color", GpuFormat.RGBA8_UNORM, metalFmt, w, h, 1, 1, MetalConst.TEX_2D, usage
        );
        fgInterpOut = device.createExtendedTexture(
            "rhodium_fg_interp_out", GpuFormat.RGBA8_UNORM, metalFmt, w, h, 1, 1, MetalConst.TEX_2D, usage
        );
        fgHasPrev = false;
        fgNeedsReset = true;
    }

    private void closeFrameGenTargets() {
        if (fgPrevColor != null) { fgPrevColor.close(); fgPrevColor = null; }
        if (fgInterpOut != null) { fgInterpOut.close(); fgInterpOut = null; }
        fgHasPrev = false;
        fgNeedsReset = true;
    }

    private void sampleAndLogFrame(MetalCommandEncoder enc, GpuTextureView view, int w, int h, int frameNum) {
        int sw = Math.min(32, w);
        int sh = Math.min(32, h);
        int ox = Math.max(0, (w - sw) / 2);
        int oy = Math.max(0, (h - sh) / 2);
        MetalBuffer rb = (MetalBuffer) device.createBuffer(() -> "rhodium_verify_rb", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) sw * sh * 4L);
        try {
            enc.copyTextureToBuffer(view.texture(), rb, 0L, 0, ox, oy, sw, sh);
            enc.waitForGpuIdle();
            long addr = rb.contentsAddress();
            int nonZero = 0;
            long sumR = 0, sumG = 0, sumB = 0;
            int maxRgb = 0;
            int count = sw * sh;
            for (int i = 0; i < count; i++) {
                int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + i * 4L));
                int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + i * 4L + 1L));
                int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(addr + i * 4L + 2L));
                sumR += r; sumG += g; sumB += b;
                int m = Math.max(r, Math.max(g, b));
                if (m > maxRgb) maxRgb = m;
                if (m > 0) nonZero++;
            }
            RhodiumCoreMod.LOGGER.info(
                "Rhodium Core FrameVerify #{}: {}x{} sample={}x{} nonZero={}/{} avgRGB=({},{},{}) maxRGB={}",
                frameNum, w, h, sw, sh, nonZero, count, sumR / count, sumG / count, sumB / count, maxRgb
            );
            String outPath = System.getProperty("rhodium.verifyFrameOut");
            if (outPath != null && !outPath.isBlank() && frameNum == 240) {
                dumpFullFramePng(enc, view, w, h, outPath);
            }
        } finally {
            rb.close();
        }
    }

    private void dumpFullFramePng(MetalCommandEncoder enc, GpuTextureView view, int w, int h, String outPath) {
        MetalBuffer full = (MetalBuffer) device.createBuffer(() -> "rhodium_verify_png", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) w * h * 4L);
        try {
            enc.copyTextureToBuffer(view.texture(), full, 0L, 0, 0, 0, w, h);
            enc.waitForGpuIdle();
            long addr = full.contentsAddress();
            // Simulate rhodium_present_blit's exact vertical mapping (row 0 = visual bottom -> bottom of screen)
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < h; y++) {
                int srcY = h - 1 - y;
                long rowBase = addr + (long) srcY * w * 4L;
                for (int x = 0; x < w; x++) {
                    long p = rowBase + (long) x * 4L;
                    int r = Byte.toUnsignedInt(MemoryUtil.memGetByte(p));
                    int g = Byte.toUnsignedInt(MemoryUtil.memGetByte(p + 1L));
                    int b = Byte.toUnsignedInt(MemoryUtil.memGetByte(p + 2L));
                    img.setRGB(x, y, (0xFF << 24) | (r << 16) | (g << 8) | b);
                }
            }
            File f = new File(outPath);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            ImageIO.write(img, "png", f);
            RhodiumCoreMod.LOGGER.info("Rhodium Core FrameVerify wrote PNG ({}x{}) to {}", w, h, outPath);
        } catch (Exception e) {
            RhodiumCoreMod.LOGGER.warn("Failed to write verify PNG", e);
        } finally {
            full.close();
        }
    }

    @Override
    public void present() {
        releaseCurrentDrawable();
        // Prefetch the next frame's drawable asynchronously only when VSync is active; in unlocked
        // immediate mode, direct acquisition avoids racing against the background prefetch queue.
        if (vsync) {
            MetalNative.layerPrefetchDrawable(caMetalLayer, VSYNC_TIMEOUT_MS);
        }
    }

    @Override
    public Collection<GpuSurface.PresentMode> supportedPresentModes() {
        return SUPPORTED_MODES;
    }

    private void releaseCurrentDrawable() {
        if (currentDrawable != 0L) {
            MetalNative.release(currentDrawable);
            currentDrawable = 0L;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (device.activeSurface() == this) {
            device.setActiveSurface(null);
        }
        closeFrameGenTargets();
        releaseCurrentDrawable();
        if (sdlMetalView != 0L) {
            SDLMetal.SDL_Metal_DestroyView(sdlMetalView);
        }
    }
}
