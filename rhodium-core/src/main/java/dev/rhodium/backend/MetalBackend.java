package dev.rhodium.backend;

import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import org.lwjgl.sdl.SDLVideo;

/**
 * First-class Minecraft 26.4 {@link GpuBackend} targeting Apple Metal directly on Apple Silicon
 * without OpenGL, Vulkan, or MoltenVK.
 */
public final class MetalBackend implements GpuBackend {
    /**
     * Returns a human-readable reason why this host cannot run Rhodium Core Metal, or {@code null} when
     * Apple Silicon Metal is supported.
     */
    public static String unsupportedReason() {
        String os = System.getProperty("os.name", "");
        if (!os.startsWith("Mac")) {
            return "macOS is required (detected " + os + ")";
        }
        String arch = System.getProperty("os.arch", "");
        if (!"aarch64".equals(arch) && !"arm64".equals(arch)) {
            return "Apple Silicon ARM64 JVM is required (detected " + arch + ")";
        }
        return null;
    }

    private static Boolean cachedHardwareMetal;

    /**
     * Probes whether a physical Apple Silicon Metal GPU ({@code MTLGPUFamilyApple7+}) is available
     * to this process. Returns {@code false} on headless virtualized macOS CI runners without GPU
     * passthrough so GPU-dependent tests skip gracefully while CPU/compiler tests still execute.
     */
    public static synchronized boolean hasHardwareMetalDevice() {
        if (cachedHardwareMetal != null) {
            return cachedHardwareMetal;
        }
        if (unsupportedReason() != null) {
            cachedHardwareMetal = false;
            return false;
        }
        try {
            MetalNative.load();
            long ctx = MetalNative.contextCreate();
            if (ctx == 0L) {
                cachedHardwareMetal = false;
                return false;
            }
            try {
                long[] limits = MetalNative.contextLimits(ctx);
                cachedHardwareMetal = limits.length > 3 && limits[3] >= 7L;
            } finally {
                MetalNative.contextDestroy(ctx);
            }
        } catch (Throwable ignored) {
            cachedHardwareMetal = false;
        }
        return cachedHardwareMetal;
    }

    @Override
    public String getName() {
        return "Metal (Rhodium Core)";
    }

    @Override
    public void loadLibrary() throws BackendCreationException {
        try {
            MetalNative.load();
        } catch (Throwable t) {
            throw new BackendCreationException(
                "Failed to load Rhodium Core native Metal bridge: " + t.getMessage(),
                BackendCreationException.Reason.PLATFORM_ERROR
            );
        }
    }

    @Override
    public void unloadLibrary() {
        // Native library remains mapped for the lifetime of the JVM.
    }

    @Override
    public long createWindow(String title, int width, int height, long flags) {
        return SDLVideo.SDL_CreateWindow(title, width, height, SDLVideo.SDL_WINDOW_METAL | flags);
    }

    private static int resolveRequestedApiMode() {
        if (Boolean.getBoolean("rhodium.metal3")) {
            return MetalConst.API_METAL_3;
        }
        String prop = System.getProperty("rhodium.api");
        if (prop != null) {
            if ("metal3".equalsIgnoreCase(prop) || "3".equals(prop) || "3.2".equals(prop)) {
                return MetalConst.API_METAL_3;
            }
            if ("metal4".equalsIgnoreCase(prop) || "4".equals(prop) || "4.0".equals(prop)) {
                return MetalConst.API_METAL_4;
            }
        }
        return RhodiumCoreMod.config().metalApiMode().nativeCode();
    }

    @Override
    public GpuDevice createDevice(String applicationName, int applicationVersion, GpuDebugOptions debugOptions)
        throws BackendCreationException {
        long ctx;
        try {
            ctx = MetalNative.contextCreate(resolveRequestedApiMode());
        } catch (RuntimeException e) {
            throw new BackendCreationException(e.getMessage(), BackendCreationException.Reason.PLATFORM_ERROR);
        }
        long[] limits = MetalNative.contextLimits(ctx);
        if (limits[3] < 7) {
            MetalNative.contextDestroy(ctx);
            throw new BackendCreationException(
                "Rhodium Core requires Apple Silicon (MTLGPUFamilyApple7 or newer)",
                BackendCreationException.Reason.PLATFORM_ERROR
            );
        }
        boolean labels = debugOptions != null && (debugOptions.useLabels() || debugOptions.useValidationLayers())
            || Boolean.getBoolean("rhodium.debug") || Boolean.getBoolean("iridis.debug");
        MetalDevice device = new MetalDevice(ctx, labels);
        String mfxSummary = !device.supportsMetalFX() ? "false"
            : ((device.isMetal4Active() ? "Metal4FX " : "MetalFX ")
                + "Spatial"
                + (device.supportsMetalFxTemporal() ? "+Temporal" : "")
                + (device.supportsMetalFxFrameGen() ? "+FrameGen" : ""));
        RhodiumCoreMod.LOGGER.info(
            "Rhodium Core {} device active: {} (Apple GPU family {}, UMA={}, Residency={}, {})",
            device.metalVersionLabel(),
            device.getDeviceInfo().name(),
            device.appleGpuFamily(),
            device.hasUnifiedMemory(),
            device.hasResidencySet(),
            mfxSummary
        );
        return new FrontendGpuDevice(device, debugOptions);
    }
}
