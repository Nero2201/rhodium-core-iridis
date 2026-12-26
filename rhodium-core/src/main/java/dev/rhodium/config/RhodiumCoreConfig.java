package dev.rhodium.config;

import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.pacing.FramePacer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Persistent configuration for the standalone Rhodium Core native Apple Metal backend
 * ({@code config/rhodium-core.properties}).
 */
public final class RhodiumCoreConfig {
    public enum MetalApiMode {
        AUTO(MetalConst.API_AUTO),
        METAL_4(MetalConst.API_METAL_4),
        METAL_3(MetalConst.API_METAL_3);

        private final int nativeCode;

        MetalApiMode(int nativeCode) {
            this.nativeCode = nativeCode;
        }

        public int nativeCode() {
            return nativeCode;
        }
    }

    public static final String FILE_NAME = "rhodium-core.properties";

    private MetalApiMode metalApiMode = MetalApiMode.AUTO;
    private FramePacer.PacingMode framePacingMode = FramePacer.PacingMode.PROMOTION_AUTO;
    private int framesInFlight = 2;
    private boolean showF3Overlay = true;
    private boolean binaryArchiveCache = true;

    public MetalApiMode metalApiMode() {
        return metalApiMode;
    }

    public void setMetalApiMode(MetalApiMode mode) {
        this.metalApiMode = mode != null ? mode : MetalApiMode.AUTO;
    }

    public FramePacer.PacingMode framePacingMode() {
        return framePacingMode;
    }

    public void setFramePacingMode(FramePacer.PacingMode mode) {
        this.framePacingMode = mode != null ? mode : FramePacer.PacingMode.PROMOTION_AUTO;
    }

    public int framesInFlight() {
        return framesInFlight;
    }

    public void setFramesInFlight(int count) {
        this.framesInFlight = Math.clamp(count, 1, 3);
    }

    public boolean showF3Overlay() {
        return showF3Overlay;
    }

    public void setShowF3Overlay(boolean enabled) {
        this.showF3Overlay = enabled;
    }

    public boolean binaryArchiveCache() {
        return binaryArchiveCache;
    }

    public void setBinaryArchiveCache(boolean enabled) {
        this.binaryArchiveCache = enabled;
    }

    public void resetDefaults() {
        this.metalApiMode = MetalApiMode.AUTO;
        this.framePacingMode = FramePacer.PacingMode.PROMOTION_AUTO;
        this.framesInFlight = 2;
        this.showF3Overlay = true;
        this.binaryArchiveCache = true;
    }

    public static RhodiumCoreConfig load(Path configDir) {
        RhodiumCoreConfig cfg = new RhodiumCoreConfig();
        if (configDir == null) return cfg;
        Path file = configDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            cfg.save(configDir);
            return cfg;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        } catch (IOException e) {
            RhodiumCoreMod.LOGGER.warn("Failed to read {}: {}", file, e.getMessage());
            return cfg;
        }
        try {
            String api = p.getProperty("metalApiMode", "AUTO").strip().toUpperCase();
            cfg.setMetalApiMode(MetalApiMode.valueOf(api));
        } catch (IllegalArgumentException ignored) {}
        try {
            String pacing = p.getProperty("framePacingMode", "PROMOTION_AUTO").strip().toUpperCase();
            cfg.setFramePacingMode(FramePacer.PacingMode.valueOf(pacing));
        } catch (IllegalArgumentException ignored) {}
        try {
            cfg.setFramesInFlight(Integer.parseInt(p.getProperty("framesInFlight", "2").strip()));
        } catch (NumberFormatException ignored) {}
        cfg.setShowF3Overlay(Boolean.parseBoolean(p.getProperty("showF3Overlay", "true").strip()));
        cfg.setBinaryArchiveCache(Boolean.parseBoolean(p.getProperty("binaryArchiveCache", "true").strip()));
        return cfg;
    }

    public void save(Path configDir) {
        if (configDir == null) return;
        try {
            Files.createDirectories(configDir);
            Properties p = new Properties();
            p.setProperty("metalApiMode", metalApiMode.name());
            p.setProperty("framePacingMode", framePacingMode.name());
            p.setProperty("framesInFlight", Integer.toString(framesInFlight));
            p.setProperty("showF3Overlay", Boolean.toString(showF3Overlay));
            p.setProperty("binaryArchiveCache", Boolean.toString(binaryArchiveCache));
            try (OutputStream out = Files.newOutputStream(configDir.resolve(FILE_NAME))) {
                p.store(out, "Rhodium Core Native Apple Metal Backend Configuration");
            }
        } catch (IOException e) {
            RhodiumCoreMod.LOGGER.warn("Failed to save {}: {}", FILE_NAME, e.getMessage());
        }
    }
}
