package dev.iridis.shaderpack;

import dev.iridis.irisapi.IridisIrisApi;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.upscale.RenderScaleController;
import dev.iridis.shaderpack.compiler.ShadercCompiler;
import dev.iridis.shaderpack.gui.IridisShadersScreen;
import dev.iridis.shaderpack.pack.BuiltInShaderPacks;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.runtime.BlockIdContext;
import dev.iridis.shaderpack.runtime.GeometryDrawCapture;
import dev.iridis.shaderpack.runtime.IridisShaderpackConfig;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import dev.iridis.shaderpack.runtime.TerrainDrawFrame;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric client entrypoint for the Iridis Iris/OptiFine shaderpack subsystem.
 */
public final class IridisShaderpackMod implements ClientModInitializer {
    public static final String MOD_ID = "iridis";
    public static final Logger LOGGER = LoggerFactory.getLogger("Iridis");

    private static IridisShaderpackConfig config;
    private static Path configDir;
    private static Path shaderpacksDir;
    private static Path cacheRootDir;
    private static volatile boolean binaryArchiveOpened;
    private static volatile ShaderPack selectedPack;
    private static volatile Map<String, String> selectedPackOptions = Map.of();
    private static volatile ShaderPackPipeline activePipeline;
    private static volatile TerrainDrawFrame capturedTerrainFrame;
    private static final GeometryDrawCapture GEOMETRY_CAPTURE = new GeometryDrawCapture();
    private static volatile String lastStatusMessage = "Vanilla Rhodium Core Metal (no shaderpack selected)";

    @Override
    public void onInitializeClient() {
        FabricLoader loader = FabricLoader.getInstance();
        Path gameDir = loader.getGameDir();
        configDir = loader.getConfigDir();
        shaderpacksDir = gameDir.resolve("shaderpacks");
        try {
            Files.createDirectories(shaderpacksDir);
        } catch (IOException ignored) {}

        // Configure persistent GLSL -> SPIR-V shaderpack cache (Rhodium Core manages MSL & MTLBinaryArchive).
        cacheRootDir = gameDir.resolve("iridis-cache");
        ShadercCompiler.setDiskCacheDir(cacheRootDir.resolve("spirv"));

        config = IridisShaderpackConfig.load(configDir);
        attachIrisApiProvider();
        registerF3Telemetry();

        if (config.shadersEnabled() && !config.shaderPackName().isEmpty()) {
            loadPackByName(config.shaderPackName());
        } else {
            LOGGER.info("Iridis Shaderpack loader ready on Rhodium Core Metal (no shaderpack selected; place Iris/OptiFine packs in shaderpacks/)");
        }
    }

    private static void registerF3Telemetry() {
        RhodiumCoreMod.registerF3StatusSupplier(() -> {
            IridisShaderpackConfig cfg = config;
            if (cfg == null || !cfg.shadersEnabled() || cfg.shaderPackName().isEmpty()) {
                return "Iridis: OFF (Vanilla)";
            }
            String packName = cfg.shaderPackName().endsWith(".zip")
                ? cfg.shaderPackName().substring(0, cfg.shaderPackName().length() - 4)
                : cfg.shaderPackName();
            ShaderPackPipeline pipe = activePipeline;
            if (pipe == null || pipe.hasFailed()) {
                return "Iridis: " + packName;
            }
            StringBuilder sb = new StringBuilder("Iridis: ").append(packName);
            String mfx = pipe.activeMetalFxLabel();
            if (mfx != null && !mfx.isEmpty()) {
                sb.append(" | ").append(mfx);
            }
            MetalDevice dev = RhodiumCoreMod.activeDevice();
            if (dev != null && dev.activeSurface() != null && dev.activeSurface().isFrameGenActive()
                && (mfx == null || !mfx.contains("FG 2x"))) {
                sb.append(" + FG 2x");
            }
            return sb.toString();
        });
    }

    private static void attachIrisApiProvider() {
        IridisIrisApi.INSTANCE.attachProvider(new IridisIrisApi.Provider() {
            @Override
            public boolean isShaderPackInUse() {
                ShaderPackPipeline p = activePipeline;
                return p != null && !p.hasFailed() && config != null && config.shadersEnabled();
            }

            @Override
            public boolean isRenderingShadowPass() {
                ShaderPackPipeline p = activePipeline;
                return p != null && p.isRenderingShadowPass();
            }

            @Override
            public float getSunPathRotation() {
                ShaderPackPipeline p = activePipeline;
                return p != null ? p.sunPathRotation() : 0.0F;
            }

            @Override
            public boolean isReverseZDuringShaders() {
                return false;
            }

            @Override
            public boolean areShadersEnabled() {
                return config != null && config.shadersEnabled();
            }

            @Override
            public void setShadersEnabledAndApply(boolean enabled) {
                setShadersEnabled(enabled);
            }

            @Override
            public Object openShaderScreen(Object parent) {
                return new IridisShadersScreen(parent instanceof Screen s ? s : null);
            }
        });
    }

    public static IridisShaderpackConfig config() {
        return config;
    }

    public static Path shaderpacksDir() {
        return shaderpacksDir;
    }

    public static ShaderPack selectedPack() {
        return selectedPack;
    }

    public static Map<String, String> selectedPackOptions() {
        return selectedPackOptions;
    }

    public static String statusMessage() {
        return lastStatusMessage;
    }

    /** Discovers all available shaderpacks: built-in RT & Enhanced packs first, then all .zip files & folders in shaderpacks/. */
    public static List<String> discoverAvailablePacks() {
        List<String> packs = new ArrayList<>();
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev == null || dev.supportsRaytracing()) {
            packs.add(BuiltInShaderPacks.RT_ID);
        }
        packs.add(BuiltInShaderPacks.ENHANCED_ID);
        if (shaderpacksDir != null && Files.isDirectory(shaderpacksDir)) {
            List<String> external = new ArrayList<>();
            try (var stream = Files.list(shaderpacksDir)) {
                stream.forEach(p -> {
                    String name = p.getFileName().toString();
                    if (name.startsWith(".")) return;
                    if (Files.isDirectory(p) || name.toLowerCase().endsWith(".zip")) {
                        external.add(name);
                    }
                });
            } catch (IOException ignored) {}
            external.sort(Comparator.comparing(String::toLowerCase));
            packs.addAll(external);
        }
        return Collections.unmodifiableList(packs);
    }

    public static synchronized void selectPack(String packName) {
        if (config == null) return;
        String clean = packName == null ? "" : packName.strip();
        config.setShaderPackName(clean);
        if (!clean.isEmpty()) {
            config.setShadersEnabled(true);
        }
        saveConfig();
        if (clean.isEmpty()) {
            selectedPack = null;
            selectedPackOptions = Map.of();
            BlockIdContext.setActiveProperties(null);
            deactivatePipeline();
            lastStatusMessage = "Vanilla Rhodium Core Metal (no shaderpack selected)";
        } else {
            loadPackByName(clean);
        }
    }

    public static synchronized void setShadersEnabled(boolean enabled) {
        if (config == null) return;
        config.setShadersEnabled(enabled);
        saveConfig();
        if (!enabled) {
            BlockIdContext.setActiveProperties(null);
            deactivatePipeline();
            lastStatusMessage = "Shaders disabled (Vanilla Rhodium Core Metal)";
        } else if (!config.shaderPackName().isEmpty()) {
            loadPackByName(config.shaderPackName());
        }
    }

    public static synchronized void setPackOptionOverrides(Map<String, String> overrides) {
        if (config == null || config.shaderPackName().isEmpty()) return;
        Map<String, String> copy = new LinkedHashMap<>(overrides);
        selectedPackOptions = Collections.unmodifiableMap(copy);
        IridisShaderpackConfig.savePackOptionOverrides(shaderpacksDir, config.shaderPackName(), copy);
        deactivatePipeline();
        lastStatusMessage = "Options updated for '" + config.shaderPackName() + "' (recompiling on next frame)";
    }

    public static synchronized void reloadActivePack() {
        if (config == null || !config.shadersEnabled() || config.shaderPackName().isEmpty()) {
            deactivatePipeline();
            return;
        }
        loadPackByName(config.shaderPackName());
    }

    public static void openShadersScreen() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.gui != null && mc.gui.screen() == null) {
            mc.gui.setScreen(new IridisShadersScreen(null));
        }
    }

    public static void toggleShadersWithToast() {
        if (config == null) return;
        boolean next = !config.shadersEnabled();
        setShadersEnabled(next);
        String packLabel = config.shaderPackName().isEmpty() ? "none" : config.shaderPackName();
        showActionBarToast(next
            ? "§aIridis: Shaders ON §7(" + packLabel + ")"
            : "§eIridis: Shaders OFF §7(Vanilla Rhodium Core Metal)");
    }

    public static void reloadActivePackWithToast() {
        if (config == null || !config.shadersEnabled() || config.shaderPackName().isEmpty()) {
            showActionBarToast("§7Iridis: No active shaderpack to reload");
            return;
        }
        reloadActivePack();
        showActionBarToast("§bIridis: Reloading §f" + config.shaderPackName() + "§b...");
    }

    private static void showActionBarToast(String message) {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gui != null && mc.gui.hud != null) {
                mc.gui.hud.setOverlayMessage(Component.literal(message), false);
            }
        } catch (Throwable ignored) {}
    }

    public static synchronized void saveConfig() {
        if (config != null && configDir != null) {
            config.save(configDir);
            applyScaleControllerSettings();
        }
    }

    private static void applyScaleControllerSettings() {
        MetalDevice device = RhodiumCoreMod.activeDevice();
        if (device == null || config == null) return;
        int fgMult = (config.frameGeneration() && device.supportsMetalFxFrameGen()) ? 2 : 1;
        device.scaleController().setFrameGenMultiplier(fgMult);
        if (!config.metalFxEnabled()) {
            device.scaleController().setMode(RenderScaleController.Mode.FIXED);
            device.scaleController().setFixedScale(1.0f);
        } else if (config.dynamicResolution()) {
            device.scaleController().setMode(RenderScaleController.Mode.AUTO_DYNAMIC);
            device.scaleController().setTargetFps(config.targetFps());
        } else {
            device.scaleController().setMode(RenderScaleController.Mode.FIXED);
            device.scaleController().setFixedScale(config.renderScale());
        }
    }

    public static synchronized void loadPackByName(String packName) {
        deactivatePipeline();
        if (BuiltInShaderPacks.RT_ID.equals(packName)) {
            selectedPack = BuiltInShaderPacks.createRtPack();
            selectedPackOptions = IridisShaderpackConfig.loadPackOptionOverrides(shaderpacksDir, packName);
            BlockIdContext.setActiveProperties(selectedPack.properties());
            triggerChunkRebuildIfInWorld();
            lastStatusMessage = "Ready: " + selectedPack.name() + " (" + selectedPack.options().size() + " options)";
            LOGGER.info("Selected built-in hardware ray tracing pack '{}' ({} options, {} material block IDs); GPU RT pipelines compile on world entry.",
                selectedPack.name(), selectedPack.options().size(), selectedPack.properties().mappedBlockCount());
            return;
        }
        if (BuiltInShaderPacks.ENHANCED_ID.equals(packName)) {
            selectedPack = BuiltInShaderPacks.createEnhancedPack();
            selectedPackOptions = IridisShaderpackConfig.loadPackOptionOverrides(shaderpacksDir, packName);
            BlockIdContext.setActiveProperties(selectedPack.properties());
            lastStatusMessage = "Ready: " + selectedPack.name() + " (" + selectedPack.options().size() + " options)";
            LOGGER.info("Selected built-in shaderpack '{}' ({} options); GPU pipelines compile on world entry.",
                selectedPack.name(), selectedPack.options().size());
            return;
        }
        loadPackFromDisk(packName);
    }

    public static synchronized void loadPackFromDisk(String packName) {
        deactivatePipeline();
        Path packPath = shaderpacksDir.resolve(packName);
        if (!Files.exists(packPath)) {
            selectedPack = null;
            BlockIdContext.setActiveProperties(null);
            lastStatusMessage = "Pack not found: " + packName;
            LOGGER.warn("Configured shaderpack '{}' not found in {}", packName, shaderpacksDir);
            return;
        }
        try {
            selectedPack = ShaderPack.load(packPath);
            selectedPackOptions = IridisShaderpackConfig.loadPackOptionOverrides(shaderpacksDir, packName);
            BlockIdContext.setActiveProperties(selectedPack.properties());
            triggerChunkRebuildIfInWorld();
            lastStatusMessage = "Loaded: " + selectedPack.name() + " (" + selectedPack.options().size() + " options)";
            LOGGER.info("Loaded Iris/OptiFine shaderpack '{}' ({} options, {} block IDs); GPU pipelines build on world entry.",
                selectedPack.name(), selectedPack.options().size(), selectedPack.properties().mappedBlockCount());
        } catch (Exception e) {
            selectedPack = null;
            BlockIdContext.setActiveProperties(null);
            lastStatusMessage = "Load failed: " + e.getMessage();
            LOGGER.error("Failed to load shaderpack '{}': {}", packName, e.getMessage(), e);
        }
    }

    private static void triggerChunkRebuildIfInWorld() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.level != null && mc.levelRenderer != null) {
                mc.execute(() -> {
                    if (mc.level != null && mc.levelRenderer != null) {
                        mc.levelRenderer.invalidateCompiledGeometry(
                            mc.level, mc.options, mc.gameRenderer.mainCamera(), mc.getBlockColors()
                        );
                    }
                });
            }
        } catch (Throwable ignored) {}
    }

    public static void setCapturedTerrainFrame(TerrainDrawFrame frame) {
        capturedTerrainFrame = frame;
    }

    public static TerrainDrawFrame consumeCapturedTerrainFrame() {
        TerrainDrawFrame f = capturedTerrainFrame;
        capturedTerrainFrame = null;
        return f;
    }

    public static GeometryDrawCapture geometryCapture() {
        return GEOMETRY_CAPTURE;
    }

    public static ShaderPackPipeline ensureActivePipeline(int width, int height) {
        return ensureActivePipeline(width, height, "world0");
    }

    /** Lazily compiles the selected shaderpack onto the active MetalDevice for the given dimension. */
    public static ShaderPackPipeline ensureActivePipeline(int width, int height, String dimension) {
        if (config == null || !config.shadersEnabled() || selectedPack == null) {
            return null;
        }
        String dim = (dimension == null || dimension.isEmpty()) ? "world0" : dimension;
        ShaderPackPipeline existing = activePipeline;
        if (existing != null && dim.equals(existing.dimension())) {
            return existing.hasFailed() ? null : existing;
        }
        MetalDevice device = RhodiumCoreMod.activeDevice();
        if (device == null) {
            return null;
        }
        synchronized (IridisShaderpackMod.class) {
            if (activePipeline != null && dim.equals(activePipeline.dimension())) {
                return activePipeline.hasFailed() ? null : activePipeline;
            }
            String prevDim = activePipeline != null ? activePipeline.dimension() : null;
            if (activePipeline != null) {
                activePipeline.close();
                activePipeline = null;
            }
            if (device.activeSurface() != null) {
                device.activeSurface().setPendingFrameGenInput(null);
            }
            if (!device.isBinaryArchiveLoaded() && !binaryArchiveOpened && cacheRootDir != null) {
                binaryArchiveOpened = true;
                Path archivePath = cacheRootDir.resolve("metal-pipelines-apple" + device.appleGpuFamily() + ".metallib");
                if (device.openBinaryArchive(archivePath)) {
                    LOGGER.info("Opened persistent Apple Metal binary archive: {}", archivePath.getFileName());
                }
            }
            if (prevDim != null) {
                LOGGER.info("Switching shaderpack '{}' dimension: {} -> {}", selectedPack.name(), prevDim, dim);
            }
            applyScaleControllerSettings();
            try {
                ShaderPackPipeline built = ShaderPackPipeline.build(
                    device, selectedPack, dim, selectedPackOptions, width, height
                );
                activePipeline = built;
                var rep = built.compilationReport();
                String terrainInfo = built.terrainPassCount() > 0
                    ? " + " + built.terrainPassCount() + " terrain/shadow"
                    : "";
                lastStatusMessage = String.format(
                    "Active: %s (%d post%s, %d ms%s)",
                    selectedPack.name(),
                    built.fullscreenPassCount() + built.computePassCount(),
                    terrainInfo,
                    rep.elapsedMs(),
                    rep.failures().isEmpty() ? "" : ", " + rep.failures().size() + " skipped"
                );
                return built;
            } catch (Throwable t) {
                lastStatusMessage = "Compile failed: " + t.getMessage();
                LOGGER.error("Shaderpack '{}' GPU initialization failed; falling back cleanly to vanilla Metal: {}",
                    selectedPack.name(), t.getMessage(), t);
                selectedPack = null;
                return null;
            }
        }
    }

    public static synchronized void deactivatePipeline() {
        ShaderPackPipeline old = activePipeline;
        activePipeline = null;
        if (old != null) {
            old.close();
        }
    }

    public static ShaderPackPipeline activePipeline() {
        return activePipeline;
    }
}
