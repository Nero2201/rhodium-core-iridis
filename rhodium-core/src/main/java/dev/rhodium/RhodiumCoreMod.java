package dev.rhodium;

import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalShaderCompiler;
import dev.rhodium.backend.MetalSurface;
import dev.rhodium.config.RhodiumCoreConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point for the Rhodium Core standalone native Apple Metal rendering backend for Minecraft 26.4.
 */
public final class RhodiumCoreMod implements ClientModInitializer {
    public static final String MOD_ID = "rhodium-core";
    public static final Logger LOGGER = LoggerFactory.getLogger("RhodiumCore");

    private static volatile MetalDevice activeDevice;
    private static volatile Path cacheDir;
    private static volatile Path configDir;
    private static volatile RhodiumCoreConfig config;
    private static final CopyOnWriteArrayList<Supplier<String>> F3_STATUS_SUPPLIERS = new CopyOnWriteArrayList<>();

    @Override
    public void onInitializeClient() {
        FabricLoader loader = FabricLoader.getInstance();
        Path gameDir = loader.getGameDir();
        configDir = loader.getConfigDir();
        cacheDir = gameDir.resolve("rhodium-core-cache");
        config = RhodiumCoreConfig.load(configDir);
        MetalShaderCompiler.setDiskCacheDir(cacheDir.resolve("msl"));

        LOGGER.info("Rhodium Core native Metal backend initialized (Java {}, OS {} {}, Arch {}, API pref={})",
            Runtime.version(),
            System.getProperty("os.name"),
            System.getProperty("os.version"),
            System.getProperty("os.arch"),
            config.metalApiMode());
    }

    public static synchronized RhodiumCoreConfig config() {
        if (config == null) {
            try {
                configDir = FabricLoader.getInstance().getConfigDir();
                config = RhodiumCoreConfig.load(configDir);
            } catch (Throwable ignored) {
                config = new RhodiumCoreConfig();
            }
        }
        return config;
    }

    public static synchronized void saveConfig() {
        if (config != null && configDir != null) {
            config.save(configDir);
        }
        applyLiveConfig();
    }

    public static void applyLiveConfig() {
        MetalDevice dev = activeDevice;
        RhodiumCoreConfig cfg = config;
        if (dev == null || cfg == null) return;
        MetalSurface surface = dev.activeSurface();
        if (surface != null) {
            surface.framePacer().setPacingMode(cfg.framePacingMode());
        }
    }

    public static void registerF3StatusSupplier(Supplier<String> supplier) {
        if (supplier != null) {
            F3_STATUS_SUPPLIERS.add(supplier);
        }
    }

    public static List<Supplier<String>> f3StatusSuppliers() {
        return F3_STATUS_SUPPLIERS;
    }

    public static Path cacheDir() {
        return cacheDir;
    }

    public static long cacheDiskSizeBytes() {
        Path dir = cacheDir;
        if (dir == null || !Files.isDirectory(dir)) return 0L;
        AtomicLong total = new AtomicLong();
        try (var stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                try {
                    total.addAndGet(Files.size(p));
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
        return total.get();
    }

    public static int clearDiskCache() {
        Path dir = cacheDir;
        if (dir == null || !Files.isDirectory(dir)) return 0;
        AtomicInteger removed = new AtomicInteger();
        try (var stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                try {
                    if (Files.deleteIfExists(p)) {
                        removed.incrementAndGet();
                    }
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
        LOGGER.info("Cleared {} cached files from {}", removed.get(), dir);
        return removed.get();
    }

    public static void setActiveDevice(MetalDevice device) {
        activeDevice = device;
        applyLiveConfig();
    }

    public static MetalDevice activeDevice() {
        return activeDevice;
    }

    public static boolean isMetalActive() {
        return activeDevice != null;
    }
}
