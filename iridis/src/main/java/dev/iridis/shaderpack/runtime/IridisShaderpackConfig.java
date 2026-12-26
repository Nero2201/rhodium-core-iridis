package dev.iridis.shaderpack.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Loads and persists Iridis settings ({@code config/iridis.properties}) as well as Iris-compatible
 * per-pack option files ({@code shaderpacks/<packName>.txt}).
 */
public final class IridisShaderpackConfig {
    public enum MetalFxMode {
        OFF,
        SPATIAL,
        TEMPORAL
    }

    private String shaderPackName = "";
    private boolean shadersEnabled = true;
    private MetalFxMode metalFxMode = MetalFxMode.TEMPORAL;
    private boolean frameGeneration = false;
    private boolean dynamicResolution = false;
    private float renderScale = 1.0f;
    private double targetFps = 120.0;

    public static IridisShaderpackConfig load(Path configDir) {
        IridisShaderpackConfig cfg = new IridisShaderpackConfig();
        Path file = configDir.resolve("iridis.properties");
        if (!Files.isRegularFile(file)) {
            cfg.save(configDir);
            return cfg;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
            cfg.shaderPackName = p.getProperty("shaderPack", "").strip();
            cfg.shadersEnabled = Boolean.parseBoolean(p.getProperty("shadersEnabled", "true"));
            String modeRaw = p.getProperty("metalFxMode", "").strip().toUpperCase();
            if (!modeRaw.isEmpty()) {
                try {
                    cfg.metalFxMode = MetalFxMode.valueOf(modeRaw);
                } catch (IllegalArgumentException ignored) {
                    cfg.metalFxMode = MetalFxMode.TEMPORAL;
                }
            } else {
                boolean enabled = Boolean.parseBoolean(p.getProperty("metalFxEnabled", "true"));
                cfg.metalFxMode = enabled ? MetalFxMode.TEMPORAL : MetalFxMode.OFF;
            }
            cfg.frameGeneration = Boolean.parseBoolean(p.getProperty("frameGeneration", "false"));
            cfg.dynamicResolution = Boolean.parseBoolean(p.getProperty("dynamicResolution", "false"));
            cfg.renderScale = Math.clamp(Float.parseFloat(p.getProperty("renderScale", "1.0")), 0.5f, 1.0f);
            cfg.targetFps = Math.clamp(Double.parseDouble(p.getProperty("targetFps", "120.0")), 30.0, 240.0);
        } catch (Exception ignored) {
            // Keep safe defaults on malformed user config.
        }
        return cfg;
    }

    public void save(Path configDir) {
        try {
            Files.createDirectories(configDir);
            Properties p = new Properties();
            p.setProperty("shaderPack", shaderPackName);
            p.setProperty("shadersEnabled", Boolean.toString(shadersEnabled));
            p.setProperty("metalFxEnabled", Boolean.toString(metalFxMode != MetalFxMode.OFF));
            p.setProperty("metalFxMode", metalFxMode.name());
            p.setProperty("frameGeneration", Boolean.toString(frameGeneration));
            p.setProperty("dynamicResolution", Boolean.toString(dynamicResolution));
            p.setProperty("renderScale", Float.toString(renderScale));
            p.setProperty("targetFps", Double.toString(targetFps));
            try (OutputStream out = Files.newOutputStream(configDir.resolve("iridis.properties"))) {
                p.store(out, "Iridis Native Metal Renderer & Shaderpack Configuration");
            }
        } catch (IOException ignored) {}
    }

    /** Loads Iris-compatible {@code shaderpacks/<packName>.txt} option overrides when present. */
    public static Map<String, String> loadPackOptionOverrides(Path shaderpacksDir, String packName) {
        Map<String, String> overrides = new LinkedHashMap<>();
        if (shaderpacksDir == null || packName == null || packName.isBlank()) {
            return overrides;
        }
        Path txt = shaderpacksDir.resolve(safeOptionFileName(packName) + ".txt");
        if (!Files.isRegularFile(txt)) {
            return overrides;
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(txt)) {
            p.load(in);
            for (String key : p.stringPropertyNames()) {
                overrides.put(key, p.getProperty(key).strip());
            }
        } catch (IOException ignored) {}
        return overrides;
    }

    /** Saves Iris-compatible {@code shaderpacks/<packName>.txt} option overrides. */
    public static void savePackOptionOverrides(Path shaderpacksDir, String packName, Map<String, String> overrides) {
        if (shaderpacksDir == null || packName == null || packName.isBlank()) {
            return;
        }
        try {
            Files.createDirectories(shaderpacksDir);
            Path txt = shaderpacksDir.resolve(safeOptionFileName(packName) + ".txt");
            if (overrides == null || overrides.isEmpty()) {
                Files.deleteIfExists(txt);
                return;
            }
            Properties p = new Properties();
            overrides.forEach(p::setProperty);
            try (OutputStream out = Files.newOutputStream(txt)) {
                p.store(out, "Iridis / Iris Shaderpack Options for " + packName);
            }
        } catch (IOException ignored) {}
    }

    private static String safeOptionFileName(String packName) {
        return packName.replace('/', '_').replace('\\', '_').replace(':', '_');
    }

    public String shaderPackName() { return shaderPackName; }
    public void setShaderPackName(String name) { this.shaderPackName = name == null ? "" : name.strip(); }
    public boolean shadersEnabled() { return shadersEnabled; }
    public void setShadersEnabled(boolean enabled) { this.shadersEnabled = enabled; }
    public boolean metalFxEnabled() { return metalFxMode != MetalFxMode.OFF; }
    public void setMetalFxEnabled(boolean enabled) {
        if (!enabled) {
            this.metalFxMode = MetalFxMode.OFF;
        } else if (this.metalFxMode == MetalFxMode.OFF) {
            this.metalFxMode = MetalFxMode.TEMPORAL;
        }
    }
    public MetalFxMode metalFxMode() { return metalFxMode; }
    public void setMetalFxMode(MetalFxMode mode) { this.metalFxMode = mode == null ? MetalFxMode.OFF : mode; }
    public boolean frameGeneration() { return frameGeneration; }
    public void setFrameGeneration(boolean enabled) { this.frameGeneration = enabled; }
    public boolean dynamicResolution() { return dynamicResolution; }
    public void setDynamicResolution(boolean enabled) { this.dynamicResolution = enabled; }
    public float renderScale() { return renderScale; }
    public void setRenderScale(float scale) { this.renderScale = Math.clamp(scale, 0.5f, 1.0f); }
    public double targetFps() { return targetFps; }
    public void setTargetFps(double fps) { this.targetFps = Math.clamp(fps, 30.0, 240.0); }
}
