package dev.rhodium.gui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalSurface;
import dev.rhodium.config.RhodiumCoreConfig;
import dev.rhodium.pacing.FramePacer;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * Standalone Rhodium Core Native Apple Metal settings screen with floating dropdown menus,
 * pill switches, live Apple Silicon hardware telemetry, and pipeline archive cache management.
 */
public final class RhodiumSettingsScreen extends Screen {
    private static final int HEADER_H = 30;
    private static final int FOOTER_H = 32;
    private static final int CONTROL_H = 21;
    private static final int CONTROL_GAP = 4;

    private final Screen parent;
    private RhodiumUi.DropdownOverlay activeDropdown;
    private int leftScrollY = 0;
    private int rightScrollY = 0;
    private String cacheStatusNote;

    // Layout geometry
    private int contentX, contentY, contentW, contentH;
    private int leftX, leftW, rightX, rightW;
    private int leftListX, leftListY, leftListW, leftListH, leftCtrlW, leftContentH;
    private int rightListX, rightListY, rightListW, rightListH, rightCtrlW, rightContentH;
    private int apiRelY, pacingRelY, fifRelY, f3RelY, cacheRelY;
    private int clearCacheRelY;
    private int resetBtnX, resetBtnY, resetBtnW, resetBtnH;
    private int doneBtnX, doneBtnY, doneBtnW, doneBtnH;

    public RhodiumSettingsScreen(Screen parent) {
        super(Component.literal("Rhodium Core — Metal Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.activeDropdown = null;
        this.cacheStatusNote = null;
        computeLayout();
    }

    public void openApiDropdownNow() {
        computeLayout();
        openMetalApiDropdown(RhodiumCoreMod.config());
    }

    private void computeLayout() {
        int margin = Math.max(10, Math.min(24, width / 28));
        contentW = Math.min(760, width - margin * 2);
        contentX = (width - contentW) / 2;
        contentY = HEADER_H + 8;
        contentH = Math.max(110, height - HEADER_H - FOOTER_H - 16);

        int colGap = 10;
        leftW = (int) (contentW * 0.54f);
        rightW = contentW - leftW - colGap;
        leftX = contentX;
        rightX = leftX + leftW + colGap;

        leftListX = leftX + 8;
        leftListY = contentY + 28;
        leftListW = leftW - 16;
        leftListH = Math.max(50, contentH - 36);

        int ly = 0;
        apiRelY = ly; ly += CONTROL_H + CONTROL_GAP;
        pacingRelY = ly; ly += CONTROL_H + CONTROL_GAP;
        fifRelY = ly; ly += CONTROL_H + CONTROL_GAP;
        f3RelY = ly; ly += CONTROL_H + CONTROL_GAP;
        cacheRelY = ly; ly += CONTROL_H;
        leftContentH = ly + 4;
        leftCtrlW = leftContentH > leftListH ? (leftListW - 6) : leftListW;
        leftScrollY = Math.clamp(leftScrollY, 0, maxLeftScroll());

        rightListX = rightX + 8;
        rightListY = contentY + 28;
        rightListW = rightW - 16;
        rightListH = Math.max(50, contentH - 36);
        clearCacheRelY = 104;
        rightContentH = clearCacheRelY + 24;
        rightCtrlW = rightContentH > rightListH ? (rightListW - 6) : rightListW;
        rightScrollY = Math.clamp(rightScrollY, 0, maxRightScroll());

        int btnH = 20;
        int btnY = height - FOOTER_H + (FOOTER_H - btnH) / 2;
        resetBtnW = 108;
        doneBtnW = 86;
        int totalBtnW = resetBtnW + doneBtnW + 8;
        int startX = (width - totalBtnW) / 2;
        resetBtnX = startX;
        resetBtnY = btnY;
        resetBtnH = btnH;
        doneBtnX = resetBtnX + resetBtnW + 8;
        doneBtnY = btnY;
        doneBtnH = btnH;
    }

    private int maxLeftScroll() {
        return Math.max(0, leftContentH - leftListH);
    }

    private int maxRightScroll() {
        return Math.max(0, rightContentH - rightListH);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        RhodiumCoreConfig cfg = RhodiumCoreMod.config();
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        computeLayout();

        RhodiumUi.drawBackdrop(g, width, height);
        int mx = activeDropdown == null ? g.mouseX() : -1000;
        int my = activeDropdown == null ? g.mouseY() : -1000;
        String hoveredTooltip = null;

        // ---- Header ----
        g.fill(0, 0, width, HEADER_H, RhodiumUi.HEADER_BG);
        g.fill(0, HEADER_H - 1, width, HEADER_H, RhodiumUi.BORDER);

        g.text(font, "Rhodium Core", contentX, 11, RhodiumUi.TEXT_PRIMARY, false);
        int badgeX = contentX + font.width("Rhodium Core") + 7;
        String badgeText = dev != null ? dev.metalVersionLabel() : "Apple Metal";
        boolean isM4 = dev != null && dev.isMetal4Active();
        RhodiumUi.drawBadge(g, font, badgeX, 9, badgeText,
            isM4 ? RhodiumUi.SUCCESS_BG : RhodiumUi.ACCENT_BG,
            isM4 ? RhodiumUi.SUCCESS : RhodiumUi.ACCENT);

        String telemetry = buildHeaderTelemetry(dev);
        int minTelX = badgeX + font.width(badgeText) + 18;
        int availTelW = (contentX + contentW) - minTelX;
        if (availTelW > 50) {
            String fit = RhodiumUi.truncate(font, telemetry, availTelW);
            g.text(font, fit, contentX + contentW - font.width(fit), 11, RhodiumUi.TEXT_SECONDARY, false);
        }

        // ---- Left Panel: Metal Engine Settings ----
        RhodiumUi.drawPanel(g, leftX, contentY, leftW, contentH, RhodiumUi.PANEL_BG, RhodiumUi.BORDER);
        g.text(font, RhodiumUi.tr("rhodium.screen.settings", "Metal Engine Settings"),
            leftX + 8, contentY + 10, RhodiumUi.ACCENT, false);
        g.fill(leftX + 8, contentY + 24, leftX + leftW - 8, contentY + 25, RhodiumUi.DIVIDER);

        boolean restartNeeded = isApiRestartRequired(cfg, dev);
        g.enableScissor(leftListX, leftListY, leftListX + leftListW, leftListY + leftListH);

        int yApi = leftListY + apiRelY - leftScrollY;
        boolean openApi = activeDropdown != null && "metalApi".equals(activeDropdown.id());
        boolean hovApi = isHitClipped(mx, my, leftListX, yApi, leftCtrlW, CONTROL_H, leftListY, leftListH);
        RhodiumUi.drawDropdownTrigger(g, font, leftListX, yApi, leftCtrlW, CONTROL_H,
            RhodiumUi.tr("rhodium.opt.api", "Metal API"),
            formatApiLabel(cfg.metalApiMode()) + (restartNeeded ? " *" : ""),
            restartNeeded, openApi, hovApi, true);
        if (hovApi) {
            hoveredTooltip = RhodiumUi.tr(
                "rhodium.opt.api.tip",
                "Selects native Metal 4.0 (macOS 26+, MTL4CommandQueue + ResidencySet) or Metal 3.2 compatibility mode. Restart Minecraft to switch active API."
            );
        }

        int yPacing = leftListY + pacingRelY - leftScrollY;
        boolean openPacing = activeDropdown != null && "pacing".equals(activeDropdown.id());
        boolean hovPacing = isHitClipped(mx, my, leftListX, yPacing, leftCtrlW, CONTROL_H, leftListY, leftListH);
        RhodiumUi.drawDropdownTrigger(g, font, leftListX, yPacing, leftCtrlW, CONTROL_H,
            RhodiumUi.tr("rhodium.opt.pacing", "Frame Pacing"),
            formatPacingLabel(cfg.framePacingMode()),
            false, openPacing, hovPacing, true);
        if (hovPacing) {
            hoveredTooltip = RhodiumUi.tr(
                "rhodium.opt.pacing.tip",
                "Controls ProMotion 120 Hz frame pacing to prevent beat-frequency stutter when VSync is active."
            );
        }

        int yFif = leftListY + fifRelY - leftScrollY;
        boolean openFif = activeDropdown != null && "fif".equals(activeDropdown.id());
        boolean hovFif = isHitClipped(mx, my, leftListX, yFif, leftCtrlW, CONTROL_H, leftListY, leftListH);
        RhodiumUi.drawDropdownTrigger(g, font, leftListX, yFif, leftCtrlW, CONTROL_H,
            RhodiumUi.tr("rhodium.opt.fif", "Frames in Flight"),
            formatFifLabel(cfg.framesInFlight()),
            false, openFif, hovFif, true);
        if (hovFif) {
            hoveredTooltip = RhodiumUi.tr(
                "rhodium.opt.fif.tip",
                "Number of GPU command buffers queued ahead of the display. 2 is optimal for 120 FPS; 1 minimizes input latency."
            );
        }

        int yF3 = leftListY + f3RelY - leftScrollY;
        boolean hovF3 = isHitClipped(mx, my, leftListX, yF3, leftCtrlW, CONTROL_H, leftListY, leftListH);
        RhodiumUi.drawTogglePill(g, font, leftListX, yF3, leftCtrlW, CONTROL_H,
            RhodiumUi.tr("rhodium.opt.f3", "F3 Metal Overlay"), null, cfg.showF3Overlay(), hovF3, true);
        if (hovF3) {
            hoveredTooltip = RhodiumUi.tr(
                "rhodium.opt.f3.tip",
                "Shows live Metal API version, GPU time, residency count, and active shader status in the F3 debug screen."
            );
        }

        int yCache = leftListY + cacheRelY - leftScrollY;
        boolean hovCache = isHitClipped(mx, my, leftListX, yCache, leftCtrlW, CONTROL_H, leftListY, leftListH);
        RhodiumUi.drawTogglePill(g, font, leftListX, yCache, leftCtrlW, CONTROL_H,
            RhodiumUi.tr("rhodium.opt.cache", "Pipeline Cache"), null, cfg.binaryArchiveCache(), hovCache, true);
        if (hovCache) {
            hoveredTooltip = RhodiumUi.tr(
                "rhodium.opt.cache.tip",
                "Caches compiled Apple Silicon GPU binaries in a persistent Metal 4 / Metal 3.2 archive for instant restarts."
            );
        }

        g.disableScissor();
        if (maxLeftScroll() > 0) {
            RhodiumUi.drawScrollbar(g, leftListX + leftListW - 3, leftListY, leftListH, leftContentH, leftScrollY);
        }

        // ---- Right Panel: Apple Silicon Hardware & Cache Status ----
        RhodiumUi.drawPanel(g, rightX, contentY, rightW, contentH, RhodiumUi.PANEL_BG, RhodiumUi.BORDER);
        g.text(font, RhodiumUi.tr("rhodium.screen.hardware", "Apple Silicon Status"),
            rightX + 8, contentY + 10, RhodiumUi.ACCENT, false);
        g.fill(rightX + 8, contentY + 24, rightX + rightW - 8, contentY + 25, RhodiumUi.DIVIDER);

        g.enableScissor(rightListX, rightListY, rightListX + rightListW, rightListY + rightListH);
        int ry = rightListY - rightScrollY;
        int cardH = 98;
        RhodiumUi.drawPanel(g, rightListX, ry, rightCtrlW, cardH, 0xB80E141E, 0xFF1F2B3E);

        int rowY = ry + 7;
        int rowStep = 15;
        drawKvRow(g, rightListX + 7, rowY, rightCtrlW - 14,
            RhodiumUi.tr("rhodium.stat.gpu", "GPU"),
            dev != null ? dev.getDeviceInfo().name() + " (Apple" + dev.appleGpuFamily() + ")" : "Apple Metal",
            RhodiumUi.TEXT_PRIMARY);
        rowY += rowStep;

        drawKvRow(g, rightListX + 7, rowY, rightCtrlW - 14,
            RhodiumUi.tr("rhodium.stat.api", "Active API"),
            dev != null ? (dev.isMetal4Active() ? "Metal 4.0 (MTL4)" : "Metal 3.2") : "—",
            isM4 ? RhodiumUi.SUCCESS : RhodiumUi.ACCENT);
        rowY += rowStep;

        String resVal = (dev != null && dev.hasResidencySet())
            ? dev.residencyAllocationCount() + " allocs"
            : (dev != null && dev.hasUnifiedMemory() ? "Unified (UMA)" : "—");
        drawKvRow(g, rightListX + 7, rowY, rightCtrlW - 14,
            dev != null && dev.hasResidencySet()
                ? RhodiumUi.tr("rhodium.stat.residency", "ResidencySet")
                : RhodiumUi.tr("rhodium.stat.memory", "Memory"),
            resVal, RhodiumUi.TEXT_SECONDARY);
        rowY += rowStep;

        String mfxCaps = dev == null ? "—"
            : (!dev.supportsMetalFX() ? RhodiumUi.tr("rhodium.ui.off", "OFF")
                : ((dev.isMetal4Active() ? "4FX " : "FX ")
                    + "S" + (dev.supportsMetalFxTemporal() ? "/T" : "")
                    + (dev.supportsMetalFxFrameGen() ? "/FG" : "")));
        drawKvRow(g, rightListX + 7, rowY, rightCtrlW - 14,
            "MetalFX", mfxCaps, RhodiumUi.ACCENT);
        rowY += rowStep;

        MetalSurface surface = dev != null ? dev.activeSurface() : null;
        String refresh = surface != null
            ? Math.round(surface.framePacer().targetFps()) + " Hz"
            : "—";
        double gpuMs = dev != null ? dev.lastGpuTimeNs() / 1e6 : 0.0;
        String perfStr = gpuMs > 0.05 ? String.format(Locale.ROOT, "%.2f ms · %s", gpuMs, refresh) : refresh;
        drawKvRow(g, rightListX + 7, rowY, rightCtrlW - 14,
            RhodiumUi.tr("rhodium.stat.timing", "GPU / Display"),
            perfStr, RhodiumUi.TEXT_PRIMARY);
        rowY += rowStep;

        String cacheSizeStr = cacheStatusNote != null ? cacheStatusNote : formatBytes(RhodiumCoreMod.cacheDiskSizeBytes());
        drawKvRow(g, rightListX + 7, rowY, rightCtrlW - 14,
            RhodiumUi.tr("rhodium.stat.cache", "Shader Cache"),
            cacheSizeStr, RhodiumUi.TEXT_SECONDARY);

        int yClear = rightListY + clearCacheRelY - rightScrollY;
        boolean hovClear = isHitClipped(mx, my, rightListX, yClear, rightCtrlW, 20, rightListY, rightListH);
        RhodiumUi.drawActionButton(g, font, rightListX, yClear, rightCtrlW, 20,
            RhodiumUi.tr("rhodium.btn.clear_cache", "Clear Pipeline Cache"),
            hovClear, true, RhodiumUi.ButtonTone.NEUTRAL);
        if (hovClear) {
            hoveredTooltip = RhodiumUi.tr(
                "rhodium.btn.clear_cache.tip",
                "Deletes cached MSL shaders and Metal binary archives in rhodium-core-cache/. They rebuild automatically."
            );
        }

        g.disableScissor();
        if (maxRightScroll() > 0) {
            RhodiumUi.drawScrollbar(g, rightListX + rightListW - 3, rightListY, rightListH, rightContentH, rightScrollY);
        }

        // ---- Footer ----
        g.fill(0, height - FOOTER_H, width, height, RhodiumUi.FOOTER_BG);
        g.fill(0, height - FOOTER_H, width, height - FOOTER_H + 1, RhodiumUi.BORDER);

        boolean hovReset = RhodiumUi.hit(mx, my, resetBtnX, resetBtnY, resetBtnW, resetBtnH);
        boolean hovDone = RhodiumUi.hit(mx, my, doneBtnX, doneBtnY, doneBtnW, doneBtnH);
        RhodiumUi.drawActionButton(g, font, resetBtnX, resetBtnY, resetBtnW, resetBtnH,
            RhodiumUi.tr("rhodium.btn.reset", "Reset Defaults"), hovReset, true, RhodiumUi.ButtonTone.NEUTRAL);
        RhodiumUi.drawActionButton(g, font, doneBtnX, doneBtnY, doneBtnW, doneBtnH,
            RhodiumUi.tr("rhodium.btn.done", "Done"), hovDone, true, RhodiumUi.ButtonTone.PRIMARY);

        if (activeDropdown != null) {
            activeDropdown.render(g, font);
        } else if (hoveredTooltip != null) {
            RhodiumUi.drawTooltip(g, font, hoveredTooltip, g.mouseX(), g.mouseY());
        }
    }

    private void drawKvRow(GuiGraphicsExtractor g, int x, int y, int w, String key, String value, int valueColor) {
        int valMax = Math.max(40, (int) (w * 0.62f));
        String vFit = RhodiumUi.truncate(font, value, valMax);
        int vw = font.width(vFit);
        int keyMax = Math.max(24, w - vw - 6);
        g.text(font, RhodiumUi.truncate(font, key, keyMax), x, y, RhodiumUi.TEXT_MUTED, false);
        g.text(font, vFit, x + w - vw, y, valueColor, false);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (activeDropdown != null) {
            activeDropdown.mouseClicked(event);
            activeDropdown = null;
            return true;
        }
        if (!event.isLeftMouse()) return super.mouseClicked(event, doubleClick);

        double mx = event.x();
        double my = event.y();
        RhodiumCoreConfig cfg = RhodiumCoreMod.config();

        if (RhodiumUi.hit(mx, my, leftListX, leftListY, leftCtrlW, leftListH)) {
            int yApi = leftListY + apiRelY - leftScrollY;
            if (isHitClipped(mx, my, leftListX, yApi, leftCtrlW, CONTROL_H, leftListY, leftListH)) {
                RhodiumUi.playClick();
                openMetalApiDropdown(cfg);
                return true;
            }
            int yPacing = leftListY + pacingRelY - leftScrollY;
            if (isHitClipped(mx, my, leftListX, yPacing, leftCtrlW, CONTROL_H, leftListY, leftListH)) {
                RhodiumUi.playClick();
                openPacingDropdown(cfg);
                return true;
            }
            int yFif = leftListY + fifRelY - leftScrollY;
            if (isHitClipped(mx, my, leftListX, yFif, leftCtrlW, CONTROL_H, leftListY, leftListH)) {
                RhodiumUi.playClick();
                openFifDropdown(cfg);
                return true;
            }
            int yF3 = leftListY + f3RelY - leftScrollY;
            if (isHitClipped(mx, my, leftListX, yF3, leftCtrlW, CONTROL_H, leftListY, leftListH)) {
                RhodiumUi.playClick();
                cfg.setShowF3Overlay(!cfg.showF3Overlay());
                RhodiumCoreMod.saveConfig();
                return true;
            }
            int yCache = leftListY + cacheRelY - leftScrollY;
            if (isHitClipped(mx, my, leftListX, yCache, leftCtrlW, CONTROL_H, leftListY, leftListH)) {
                RhodiumUi.playClick();
                cfg.setBinaryArchiveCache(!cfg.binaryArchiveCache());
                RhodiumCoreMod.saveConfig();
                return true;
            }
        }

        int yClear = rightListY + clearCacheRelY - rightScrollY;
        if (isHitClipped(mx, my, rightListX, yClear, rightCtrlW, 20, rightListY, rightListH)) {
            RhodiumUi.playClick();
            int removed = RhodiumCoreMod.clearDiskCache();
            cacheStatusNote = RhodiumUi.tr("rhodium.stat.cache_cleared", "Cleared (%d files)", removed);
            return true;
        }

        if (RhodiumUi.hit(mx, my, resetBtnX, resetBtnY, resetBtnW, resetBtnH)) {
            RhodiumUi.playClick();
            cfg.resetDefaults();
            RhodiumCoreMod.saveConfig();
            return true;
        }
        if (RhodiumUi.hit(mx, my, doneBtnX, doneBtnY, doneBtnW, doneBtnH)) {
            RhodiumUi.playClick();
            this.onClose();
            return true;
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double scrollX, double scrollYDelta) {
        if (activeDropdown != null) {
            return activeDropdown.mouseScrolled(mx, my, scrollYDelta);
        }
        if (RhodiumUi.hit(mx, my, leftListX, leftListY, leftListW, leftListH)) {
            leftScrollY = Math.clamp(leftScrollY - (int) Math.round(scrollYDelta * 20.0), 0, maxLeftScroll());
            return true;
        }
        if (RhodiumUi.hit(mx, my, rightListX, rightListY, rightListW, rightListH)) {
            rightScrollY = Math.clamp(rightScrollY - (int) Math.round(scrollYDelta * 20.0), 0, maxRightScroll());
            return true;
        }
        return super.mouseScrolled(mx, my, scrollX, scrollYDelta);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (activeDropdown != null && activeDropdown.isEscapeKey(event)) {
            activeDropdown = null;
            return true;
        }
        if (event.key() == InputConstants.KEY_ESCAPE) {
            this.onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(parent);
    }

    private void openMetalApiDropdown(RhodiumCoreConfig cfg) {
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        boolean hasM4 = dev == null || dev.supportsMetal4();
        List<RhodiumUi.DropdownItem> items = List.of(
            new RhodiumUi.DropdownItem(
                "AUTO",
                RhodiumUi.tr("rhodium.api.auto", "Auto (Best)"),
                RhodiumUi.tr("rhodium.api.auto.sub", "Metal 4.0 on macOS 26+, Metal 3.2 fallback"),
                RhodiumUi.tr("rhodium.badge.rec", "Best"),
                cfg.metalApiMode() == RhodiumCoreConfig.MetalApiMode.AUTO
            ),
            new RhodiumUi.DropdownItem(
                "METAL_4",
                "Metal 4.0",
                RhodiumUi.tr("rhodium.api.m4.sub", "MTL4CommandQueue + ResidencySet + Metal4FX"),
                hasM4 ? "macOS 26+" : "N/A",
                cfg.metalApiMode() == RhodiumCoreConfig.MetalApiMode.METAL_4
            ),
            new RhodiumUi.DropdownItem(
                "METAL_3",
                "Metal 3.2",
                RhodiumUi.tr("rhodium.api.m3.sub", "Classic Metal 3.2 compatibility backend"),
                "Compat",
                cfg.metalApiMode() == RhodiumCoreConfig.MetalApiMode.METAL_3
            )
        );
        int anchorY = leftListY + apiRelY - leftScrollY;
        activeDropdown = new RhodiumUi.DropdownOverlay(
            "metalApi", leftListX, anchorY, leftCtrlW, CONTROL_H, width, height, items,
            chosen -> {
                cfg.setMetalApiMode(RhodiumCoreConfig.MetalApiMode.valueOf(chosen.value()));
                RhodiumCoreMod.saveConfig();
            }
        );
    }

    private void openPacingDropdown(RhodiumCoreConfig cfg) {
        List<RhodiumUi.DropdownItem> items = List.of(
            new RhodiumUi.DropdownItem(
                "PROMOTION_AUTO",
                RhodiumUi.tr("rhodium.pacing.auto", "ProMotion Auto"),
                RhodiumUi.tr("rhodium.pacing.auto.sub", "Quantized 120 Hz pacing (no beat stutter)"),
                "120 Hz",
                cfg.framePacingMode() == FramePacer.PacingMode.PROMOTION_AUTO
            ),
            new RhodiumUi.DropdownItem(
                "VSYNC_STANDARD",
                RhodiumUi.tr("rhodium.pacing.vsync", "Standard VSync"),
                RhodiumUi.tr("rhodium.pacing.vsync.sub", "Default macOS displaySync timing"),
                null,
                cfg.framePacingMode() == FramePacer.PacingMode.VSYNC_STANDARD
            ),
            new RhodiumUi.DropdownItem(
                "LOW_LATENCY",
                RhodiumUi.tr("rhodium.pacing.lowlat", "Low Latency"),
                RhodiumUi.tr("rhodium.pacing.lowlat.sub", "Immediate presentation for competitive play"),
                "Fast",
                cfg.framePacingMode() == FramePacer.PacingMode.LOW_LATENCY
            )
        );
        int anchorY = leftListY + pacingRelY - leftScrollY;
        activeDropdown = new RhodiumUi.DropdownOverlay(
            "pacing", leftListX, anchorY, leftCtrlW, CONTROL_H, width, height, items,
            chosen -> {
                cfg.setFramePacingMode(FramePacer.PacingMode.valueOf(chosen.value()));
                RhodiumCoreMod.saveConfig();
            }
        );
    }

    private void openFifDropdown(RhodiumCoreConfig cfg) {
        List<RhodiumUi.DropdownItem> items = List.of(
            new RhodiumUi.DropdownItem(
                "1", "1 — " + RhodiumUi.tr("rhodium.fif.1", "Lowest Latency"),
                RhodiumUi.tr("rhodium.fif.1.sub", "Minimal input lag, slightly lower peak FPS"), null,
                cfg.framesInFlight() == 1
            ),
            new RhodiumUi.DropdownItem(
                "2", "2 — " + RhodiumUi.tr("rhodium.fif.2", "Balanced"),
                RhodiumUi.tr("rhodium.fif.2.sub", "Optimal overlap for 120 FPS ProMotion"),
                RhodiumUi.tr("rhodium.badge.rec", "Best"),
                cfg.framesInFlight() == 2
            ),
            new RhodiumUi.DropdownItem(
                "3", "3 — " + RhodiumUi.tr("rhodium.fif.3", "Max Throughput"),
                RhodiumUi.tr("rhodium.fif.3.sub", "Smoothest heavy scenes, +1 frame latency"), null,
                cfg.framesInFlight() == 3
            )
        );
        int anchorY = leftListY + fifRelY - leftScrollY;
        activeDropdown = new RhodiumUi.DropdownOverlay(
            "fif", leftListX, anchorY, leftCtrlW, CONTROL_H, width, height, items,
            chosen -> {
                cfg.setFramesInFlight(Integer.parseInt(chosen.value()));
                RhodiumCoreMod.saveConfig();
            }
        );
    }

    private static boolean isApiRestartRequired(RhodiumCoreConfig cfg, MetalDevice dev) {
        if (dev == null) return false;
        return switch (cfg.metalApiMode()) {
            case METAL_3 -> dev.isMetal4Active();
            case METAL_4 -> !dev.isMetal4Active() && dev.supportsMetal4();
            case AUTO -> !dev.isMetal4Active() && dev.supportsMetal4();
        };
    }

    private static String buildHeaderTelemetry(MetalDevice dev) {
        if (dev == null) return "Apple Metal";
        double gpuMs = dev.lastGpuTimeNs() / 1e6;
        String msPart = gpuMs > 0.05 ? String.format(Locale.ROOT, " · %.1f ms", gpuMs) : "";
        return dev.getDeviceInfo().name() + " · Apple" + dev.appleGpuFamily() + msPart;
    }

    private static String formatApiLabel(RhodiumCoreConfig.MetalApiMode mode) {
        return switch (mode) {
            case AUTO -> RhodiumUi.tr("rhodium.api.auto.short", "Auto");
            case METAL_4 -> "Metal 4.0";
            case METAL_3 -> "Metal 3.2";
        };
    }

    private static String formatPacingLabel(FramePacer.PacingMode mode) {
        return switch (mode) {
            case PROMOTION_AUTO -> "ProMotion";
            case VSYNC_STANDARD -> "VSync";
            case LOW_LATENCY -> RhodiumUi.tr("rhodium.pacing.lowlat.short", "Low Lat.");
        };
    }

    private static String formatFifLabel(int fif) {
        return fif + (fif == 2 ? " (" + RhodiumUi.tr("rhodium.fif.2.short", "Bal.") + ")" : "");
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static boolean isHitClipped(double mx, double my, int x, int y, int w, int h, int clipY, int clipH) {
        int top = Math.max(clipY, y);
        int bottom = Math.min(clipY + clipH, y + h);
        return bottom > top && RhodiumUi.hit(mx, my, x, top, w, bottom - top);
    }
}
