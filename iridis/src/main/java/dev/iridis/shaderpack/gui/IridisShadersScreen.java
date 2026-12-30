package dev.iridis.shaderpack.gui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.pack.BuiltInShaderPacks;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.runtime.IridisShaderpackConfig;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.gui.RhodiumUi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * Modern 2-column Iridis Shaders & MetalFX dashboard featuring scrollable shaderpack cards,
 * real dropdown selection menus (no click-cycling), pill switches, and live Apple Silicon GPU telemetry.
 */
public final class IridisShadersScreen extends Screen {
    private static final int HEADER_H = 30;
    private static final int FOOTER_H = 32;
    private static final int PACK_CARD_H = 26;
    private static final int PACK_CARD_GAP = 4;
    private static final int CONTROL_H = 21;
    private static final int CONTROL_GAP = 4;

    private final Screen parent;
    private List<String> availablePacks = List.of();
    private int packScrollY = 0;
    private int rightScrollY = 0;
    private IridisUi.DropdownOverlay activeDropdown;

    // Layout geometry recomputed on init / resize
    private int contentX, contentY, contentW, contentH;
    private int leftX, leftW, rightX, rightW;
    private int packListX, packListY, packListW, packListH;
    private int folderBtnX, folderBtnY, folderBtnW, folderBtnH;

    // Right-column scrollable viewport + relative Y positions
    private int rightListX, rightListY, rightListW, rightListH;
    private int ctrlW;
    private int shadersRelY, mfxModeRelY, scaleRelY, targetFpsRelY, frameGenRelY, infoRelY, rightContentH;

    // Footer buttons
    private int optionsBtnX, optionsBtnY, optionsBtnW, optionsBtnH;
    private int reloadBtnX, reloadBtnY, reloadBtnW, reloadBtnH;
    private int doneBtnX, doneBtnY, doneBtnW, doneBtnH;

    public IridisShadersScreen(Screen parent) {
        super(Component.literal("Iridis — Shaders & MetalFX"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.availablePacks = IridisShaderpackMod.discoverAvailablePacks();
        this.activeDropdown = null;
        computeLayout();
    }

    /** Public helper for opening the MetalFX dropdown programmatically or via keyboard shortcuts. */
    public void openScaleDropdownNow() {
        IridisShaderpackConfig cfg = IridisShaderpackMod.config();
        if (cfg != null && cfg.metalFxEnabled()) {
            computeLayout();
            openScaleDropdown(cfg);
        }
    }

    private void computeLayout() {
        int margin = Math.max(10, Math.min(24, width / 28));
        contentW = Math.min(760, width - margin * 2);
        contentX = (width - contentW) / 2;
        contentY = HEADER_H + 8;
        contentH = Math.max(110, height - HEADER_H - FOOTER_H - 16);

        int colGap = 10;
        leftW = (int) (contentW * 0.52f);
        rightW = contentW - leftW - colGap;
        leftX = contentX;
        rightX = leftX + leftW + colGap;

        folderBtnW = 54;
        folderBtnH = 16;
        folderBtnX = leftX + leftW - folderBtnW - 8;
        folderBtnY = contentY + 6;

        packListX = leftX + 8;
        packListY = contentY + 28;
        packListW = leftW - 16;
        packListH = Math.max(50, contentH - 36);

        rightListX = rightX + 8;
        rightListY = contentY + 28;
        rightListW = rightW - 16;
        rightListH = Math.max(50, contentH - 36);

        IridisShaderpackConfig cfg = IridisShaderpackMod.config();
        boolean showTargetFps = cfg != null && cfg.metalFxEnabled() && cfg.dynamicResolution();

        int ry = 0;
        shadersRelY = ry;
        ry += CONTROL_H + CONTROL_GAP;
        mfxModeRelY = ry;
        ry += CONTROL_H + CONTROL_GAP;
        scaleRelY = ry;
        ry += CONTROL_H + CONTROL_GAP;
        if (showTargetFps) {
            targetFpsRelY = ry;
            ry += CONTROL_H + CONTROL_GAP;
        } else {
            targetFpsRelY = -1000;
        }
        frameGenRelY = ry;
        ry += CONTROL_H + 6;
        infoRelY = ry;
        rightContentH = ry + 34;

        boolean rightNeedsScroll = rightContentH > rightListH;
        ctrlW = rightNeedsScroll ? (rightListW - 6) : rightListW;
        rightScrollY = Math.clamp(rightScrollY, 0, maxRightScroll());

        // Footer buttons centered
        int btnH = 20;
        int btnY = height - FOOTER_H + (FOOTER_H - btnH) / 2;
        optionsBtnW = Math.min(130, Math.max(106, contentW / 3));
        reloadBtnW = 78;
        doneBtnW = 80;
        int totalBtnW = optionsBtnW + reloadBtnW + doneBtnW + 14;
        int startX = (width - totalBtnW) / 2;
        optionsBtnX = startX;
        optionsBtnY = btnY;
        optionsBtnH = btnH;
        reloadBtnX = optionsBtnX + optionsBtnW + 7;
        reloadBtnY = btnY;
        reloadBtnH = btnH;
        doneBtnX = reloadBtnX + reloadBtnW + 7;
        doneBtnY = btnY;
        doneBtnH = btnH;

        packScrollY = Math.clamp(packScrollY, 0, maxPackScroll());
    }

    private int totalPackEntries() {
        return 1 + availablePacks.size();
    }

    private int packContentHeight() {
        int n = totalPackEntries();
        return n * PACK_CARD_H + Math.max(0, n - 1) * PACK_CARD_GAP;
    }

    private int maxPackScroll() {
        return Math.max(0, packContentHeight() - packListH);
    }

    private int maxRightScroll() {
        return Math.max(0, rightContentH - rightListH);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        IridisShaderpackConfig cfg = IridisShaderpackMod.config();
        computeLayout();

        IridisUi.drawBackdrop(g, width, height);
        int mx = activeDropdown == null ? g.mouseX() : -1000;
        int my = activeDropdown == null ? g.mouseY() : -1000;
        String hoveredTooltip = null;

        // ---- Sleek Single-Row Top Toolbar ----
        g.fill(0, 0, width, HEADER_H, IridisUi.HEADER_BG);
        g.fill(0, HEADER_H - 1, width, HEADER_H, IridisUi.BORDER);

        g.text(font, "Iridis", contentX, 11, IridisUi.TEXT_PRIMARY, false);
        int badgeX = contentX + font.width("Iridis") + 7;
        MetalDevice hdrDev = RhodiumCoreMod.activeDevice();
        boolean hdrM4 = hdrDev != null && hdrDev.isMetal4Active();
        String badgeText = "Rhodium Core " + (hdrDev != null ? hdrDev.metalVersionLabel() : "Metal");
        IridisUi.drawBadge(g, font, badgeX, 9, badgeText,
            hdrM4 ? IridisUi.SUCCESS_BG : IridisUi.ACCENT_BG,
            hdrM4 ? IridisUi.SUCCESS : IridisUi.ACCENT);

        String telemetry = buildTelemetryText();
        int minTelX = badgeX + font.width(badgeText) + 18;
        int availTelW = (contentX + contentW) - minTelX;
        if (availTelW > 60) {
            String fitTel = IridisUi.truncate(font, telemetry, availTelW);
            g.text(font, fitTel, contentX + contentW - font.width(fitTel), 11, IridisUi.TEXT_SECONDARY, false);
        }

        // ---- Left Column: Shaderpacks ----
        IridisUi.drawPanel(g, leftX, contentY, leftW, contentH, IridisUi.PANEL_BG, IridisUi.BORDER);
        String packHeader = "Shaderpacks (" + availablePacks.size() + ")";
        g.text(font, IridisUi.truncate(font, packHeader, folderBtnX - (leftX + 12)),
            leftX + 8, contentY + 10, IridisUi.ACCENT, false);

        boolean hovFolder = IridisUi.hit(mx, my, folderBtnX, folderBtnY, folderBtnW, folderBtnH);
        IridisUi.drawActionButton(g, font, folderBtnX, folderBtnY, folderBtnW, folderBtnH,
            RhodiumUi.tr("iridis.btn.folder", "Folder"), hovFolder, true, IridisUi.ButtonTone.NEUTRAL);
        if (hovFolder) {
            hoveredTooltip = RhodiumUi.tr("iridis.btn.folder.tip",
                "Opens the shaderpacks/ folder in Finder. Drop Iris/OptiFine .zip packs inside and click Reload.");
        }
        g.fill(leftX + 8, contentY + 24, leftX + leftW - 8, contentY + 25, IridisUi.DIVIDER);

        boolean hasPackScroll = maxPackScroll() > 0;
        int cardW = hasPackScroll ? packListW - 6 : packListW;
        String currentPackName = cfg != null ? cfg.shaderPackName() : "";
        boolean shadersOn = cfg != null && cfg.shadersEnabled();

        g.enableScissor(packListX, packListY, packListX + packListW, packListY + packListH);
        for (int i = 0; i < totalPackEntries(); i++) {
            int cy = packListY + i * (PACK_CARD_H + PACK_CARD_GAP) - packScrollY;
            if (cy + PACK_CARD_H < packListY || cy > packListY + packListH) continue;

            boolean isOffCard = (i == 0);
            String rawName = isOffCard ? "" : availablePacks.get(i - 1);
            boolean selected = isOffCard
                ? (!shadersOn || currentPackName.isEmpty())
                : (shadersOn && rawName.equals(currentPackName));
            boolean hov = isHitClipped(mx, my, packListX, cy, cardW, PACK_CARD_H, packListY, packListH);

            int bg = selected ? IridisUi.CARD_SELECTED : (hov ? IridisUi.CARD_HOVER : IridisUi.CARD_BG);
            int border = selected ? IridisUi.BORDER_ACCENT : (hov ? IridisUi.BORDER_HOVER : IridisUi.BORDER);
            IridisUi.drawPanel(g, packListX, cy, cardW, PACK_CARD_H, bg, border);
            if (selected) {
                g.fill(packListX + 1, cy + 1, packListX + 3, cy + PACK_CARD_H - 1, IridisUi.ACCENT);
            }

            String title;
            String subtitle;
            boolean isRtCard = BuiltInShaderPacks.RT_ID.equals(rawName);
            if (isOffCard) {
                title = RhodiumUi.tr("iridis.pack.off", "Off — Vanilla Rhodium Core");
                subtitle = RhodiumUi.tr("iridis.pack.off.sub", "Native Apple Metal without shaders (Max FPS)");
            } else if (isRtCard) {
                title = RhodiumUi.tr("iridis.pack.rt", "Iridis RT (Metal 4 Ray Tracing)");
                subtitle = RhodiumUi.tr("iridis.pack.rt.sub", "Hardware RT · Colored GI, reflections & stained-glass light");
            } else if (BuiltInShaderPacks.ENHANCED_ID.equals(rawName)) {
                title = RhodiumUi.tr("iridis.pack.builtin", "Iridis Enhanced (Built-in)");
                subtitle = RhodiumUi.tr("iridis.pack.builtin.sub", "Integrated lightweight post shaderpack");
            } else {
                title = rawName.endsWith(".zip") ? rawName.substring(0, rawName.length() - 4) : rawName;
                subtitle = rawName.endsWith(".zip")
                    ? "Iris / OptiFine (.zip)"
                    : RhodiumUi.tr("iridis.pack.dir", "Iris / OptiFine folder");
            }

            int badgeReserve = 0;
            if (selected) {
                String badge = RhodiumUi.tr("iridis.badge.active", "Active");
                int bw = font.width(badge) + 10;
                IridisUi.drawBadge(g, font, packListX + cardW - bw - 5, cy + 6, badge, IridisUi.SUCCESS_BG, IridisUi.SUCCESS);
                badgeReserve = bw + 10;
            } else if (isRtCard) {
                String badge = "RT";
                int bw = font.width(badge) + 10;
                IridisUi.drawBadge(g, font, packListX + cardW - bw - 5, cy + 6, badge, IridisUi.ACCENT_BG, IridisUi.ACCENT);
                badgeReserve = bw + 10;
            }
            int maxTextW = Math.max(30, cardW - 18 - badgeReserve);
            g.text(font, IridisUi.truncate(font, title, maxTextW), packListX + 8, cy + 4,
                selected ? IridisUi.TEXT_PRIMARY : (hov ? IridisUi.TEXT_PRIMARY : 0xFFE2E8F0), false);
            g.text(font, IridisUi.truncate(font, subtitle, maxTextW), packListX + 8, cy + 14, IridisUi.TEXT_MUTED, false);
        }
        g.disableScissor();
        if (hasPackScroll) {
            IridisUi.drawScrollbar(g, packListX + packListW - 3, packListY, packListH, packContentHeight(), packScrollY);
        }

        // ---- Right Column: MetalFX & Performance (Cleanly Scrollable) ----
        IridisUi.drawPanel(g, rightX, contentY, rightW, contentH, IridisUi.PANEL_BG, IridisUi.BORDER);
        g.text(font, "MetalFX & Performance", rightX + 8, contentY + 10, IridisUi.ACCENT, false);
        g.fill(rightX + 8, contentY + 24, rightX + rightW - 8, contentY + 25, IridisUi.DIVIDER);

        if (cfg != null) {
            g.enableScissor(rightListX, rightListY, rightListX + rightListW, rightListY + rightListH);

            int yShaders = rightListY + shadersRelY - rightScrollY;
            boolean hovShaders = isHitClipped(mx, my, rightListX, yShaders, ctrlW, CONTROL_H, rightListY, rightListH);
            IridisUi.drawTogglePill(g, font, rightListX, yShaders, ctrlW, CONTROL_H,
                RhodiumUi.tr("iridis.opt.shaders", "Shaders"), null, cfg.shadersEnabled(), hovShaders, true);
            if (hovShaders) {
                hoveredTooltip = RhodiumUi.tr("iridis.opt.shaders.tip",
                    "Toggles shaderpacks globally (Hotkey: K). Rhodium Core Native Metal stays active.");
            }

            int yMfx = rightListY + mfxModeRelY - rightScrollY;
            boolean openMfx = activeDropdown != null && "mfxMode".equals(activeDropdown.id());
            boolean hovMfx = isHitClipped(mx, my, rightListX, yMfx, ctrlW, CONTROL_H, rightListY, rightListH);
            IridisUi.drawDropdownTrigger(g, font, rightListX, yMfx, ctrlW, CONTROL_H,
                "MetalFX", formatMetalFxModeLabel(cfg), false, openMfx, hovMfx, true);
            if (hovMfx) {
                hoveredTooltip = RhodiumUi.tr("iridis.opt.mfx.tip",
                    "Select Apple Silicon hardware upscaling (MetalFX Temporal with Halton jitter, Spatial, or Off).");
            }

            int yScale = rightListY + scaleRelY - rightScrollY;
            boolean scaleEnabled = cfg.metalFxEnabled();
            boolean openScale = activeDropdown != null && "scale".equals(activeDropdown.id());
            boolean hovScale = isHitClipped(mx, my, rightListX, yScale, ctrlW, CONTROL_H, rightListY, rightListH);
            IridisUi.drawDropdownTrigger(g, font, rightListX, yScale, ctrlW, CONTROL_H,
                RhodiumUi.tr("iridis.opt.scale", "Render Scale"), formatScaleLabel(cfg), false, openScale, hovScale, scaleEnabled);
            if (hovScale) {
                hoveredTooltip = buildScaleTooltip(cfg);
            }

            if (targetFpsRelY >= 0) {
                int yFps = rightListY + targetFpsRelY - rightScrollY;
                boolean openFps = activeDropdown != null && "targetFps".equals(activeDropdown.id());
                boolean hovFps = isHitClipped(mx, my, rightListX, yFps, ctrlW, CONTROL_H, rightListY, rightListH);
                IridisUi.drawDropdownTrigger(g, font, rightListX, yFps, ctrlW, CONTROL_H,
                    RhodiumUi.tr("iridis.opt.target_fps", "Target FPS"), Math.round(cfg.targetFps()) + " FPS", false, openFps, hovFps, true);
                if (hovFps) {
                    hoveredTooltip = RhodiumUi.tr("iridis.opt.target_fps.tip",
                        "Target framerate for Auto Dynamic Resolution (half real FPS suffices with FrameGen 2×).");
                }
            }

            int yFg = rightListY + frameGenRelY - rightScrollY;
            MetalDevice dev = RhodiumCoreMod.activeDevice();
            boolean supportsFg = dev != null && dev.supportsMetalFxFrameGen();
            boolean hovFg = isHitClipped(mx, my, rightListX, yFg, ctrlW, CONTROL_H, rightListY, rightListH);
            IridisUi.drawTogglePill(g, font, rightListX, yFg, ctrlW, CONTROL_H,
                "FrameGen 2×", null, supportsFg && cfg.frameGeneration(), hovFg, supportsFg);
            if (hovFg) {
                hoveredTooltip = supportsFg
                    ? RhodiumUi.tr("iridis.opt.fg.tip",
                        "Hardware MetalFX Frame Generation (MTLFXFrameInterpolator) with native uiTexture HUD separation for 2× smooth FPS.")
                    : RhodiumUi.tr("iridis.opt.fg.unavail",
                        "Requires Apple Silicon running macOS 26+ with MetalFX Frame Generation.");
            }

            // Compact live status footer card inside right panel
            int yInfo = rightListY + infoRelY - rightScrollY;
            IridisUi.drawPanel(g, rightListX, yInfo, ctrlW, 32, 0xB80E141E, 0xFF1F2B3E);
            ShaderPackPipeline pipe = IridisShaderpackMod.activePipeline();
            String pipeLine = (pipe != null && !pipe.hasFailed())
                ? pipe.activeMetalFxLabel() + (pipe.computePassCount() > 0 ? " · Compute" : "")
                : IridisShaderpackMod.statusMessage();
            g.text(font, IridisUi.truncate(font, pipeLine, ctrlW - 14), rightListX + 7, yInfo + 6, IridisUi.TEXT_PRIMARY, false);
            g.text(font, IridisUi.truncate(font, RhodiumUi.tr("iridis.hotkeys.hint", "Hotkeys: O Menu · K Toggle · R Reload"), ctrlW - 14),
                rightListX + 7, yInfo + 18, IridisUi.TEXT_MUTED, false);

            g.disableScissor();
            if (maxRightScroll() > 0) {
                IridisUi.drawScrollbar(g, rightListX + rightListW - 3, rightListY, rightListH, rightContentH, rightScrollY);
            }
        }

        // ---- Bottom Footer ----
        g.fill(0, height - FOOTER_H, width, height, IridisUi.FOOTER_BG);
        g.fill(0, height - FOOTER_H, width, height - FOOTER_H + 1, IridisUi.BORDER);

        ShaderPack activePack = IridisShaderpackMod.selectedPack();
        boolean hasPackOpts = cfg != null && cfg.shadersEnabled() && activePack != null && !activePack.options().isEmpty();
        boolean hovOpts = IridisUi.hit(mx, my, optionsBtnX, optionsBtnY, optionsBtnW, optionsBtnH);
        boolean hovReload = IridisUi.hit(mx, my, reloadBtnX, reloadBtnY, reloadBtnW, reloadBtnH);
        boolean hovDone = IridisUi.hit(mx, my, doneBtnX, doneBtnY, doneBtnW, doneBtnH);

        IridisUi.drawActionButton(g, font, optionsBtnX, optionsBtnY, optionsBtnW, optionsBtnH,
            RhodiumUi.tr("iridis.btn.options", "Shader Options…"), hovOpts, hasPackOpts, IridisUi.ButtonTone.PRIMARY);
        IridisUi.drawActionButton(g, font, reloadBtnX, reloadBtnY, reloadBtnW, reloadBtnH,
            RhodiumUi.tr("iridis.btn.reload", "Reload"), hovReload, true, IridisUi.ButtonTone.NEUTRAL);
        IridisUi.drawActionButton(g, font, doneBtnX, doneBtnY, doneBtnW, doneBtnH,
            RhodiumUi.tr("rhodium.btn.done", "Done"), hovDone, true, IridisUi.ButtonTone.NEUTRAL);

        if (hovOpts && !hasPackOpts) {
            hoveredTooltip = RhodiumUi.tr("iridis.btn.options.disabled", "Select an active shaderpack with options first.");
        }

        if (activeDropdown != null) {
            activeDropdown.render(g, font);
        } else if (hoveredTooltip != null) {
            IridisUi.drawTooltip(g, font, hoveredTooltip, g.mouseX(), g.mouseY());
        }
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
        IridisShaderpackConfig cfg = IridisShaderpackMod.config();

        if (IridisUi.hit(mx, my, folderBtnX, folderBtnY, folderBtnW, folderBtnH)) {
            IridisUi.playClick();
            openShaderpacksFolder();
            return true;
        }

        if (IridisUi.hit(mx, my, packListX, packListY, packListW, packListH)) {
            int relY = (int) (my - packListY + packScrollY);
            int stride = PACK_CARD_H + PACK_CARD_GAP;
            int idx = relY / stride;
            if (idx >= 0 && idx < totalPackEntries() && (relY % stride) < PACK_CARD_H) {
                IridisUi.playClick();
                if (idx == 0) {
                    IridisShaderpackMod.selectPack("");
                } else {
                    String packName = availablePacks.get(idx - 1);
                    boolean alreadyActive = cfg != null && cfg.shadersEnabled() && packName.equals(cfg.shaderPackName());
                    if (alreadyActive && doubleClick) {
                        ShaderPack sp = IridisShaderpackMod.selectedPack();
                        if (sp != null && !sp.options().isEmpty()) {
                            Minecraft.getInstance().gui.setScreen(new IridisShaderOptionsScreen(this, sp));
                            return true;
                        }
                    }
                    IridisShaderpackMod.selectPack(packName);
                }
                return true;
            }
        }

        if (cfg != null && IridisUi.hit(mx, my, rightListX, rightListY, ctrlW, rightListH)) {
            int yShaders = rightListY + shadersRelY - rightScrollY;
            if (isHitClipped(mx, my, rightListX, yShaders, ctrlW, CONTROL_H, rightListY, rightListH)) {
                IridisUi.playClick();
                IridisShaderpackMod.setShadersEnabled(!cfg.shadersEnabled());
                return true;
            }
            int yMfx = rightListY + mfxModeRelY - rightScrollY;
            if (isHitClipped(mx, my, rightListX, yMfx, ctrlW, CONTROL_H, rightListY, rightListH)) {
                IridisUi.playClick();
                openMetalFxModeDropdown(cfg);
                return true;
            }
            int yScale = rightListY + scaleRelY - rightScrollY;
            if (cfg.metalFxEnabled() && isHitClipped(mx, my, rightListX, yScale, ctrlW, CONTROL_H, rightListY, rightListH)) {
                IridisUi.playClick();
                openScaleDropdown(cfg);
                return true;
            }
            if (targetFpsRelY >= 0) {
                int yFps = rightListY + targetFpsRelY - rightScrollY;
                if (isHitClipped(mx, my, rightListX, yFps, ctrlW, CONTROL_H, rightListY, rightListH)) {
                    IridisUi.playClick();
                    openTargetFpsDropdown(cfg);
                    return true;
                }
            }
            int yFg = rightListY + frameGenRelY - rightScrollY;
            MetalDevice dev = RhodiumCoreMod.activeDevice();
            if (dev != null && dev.supportsMetalFxFrameGen()
                && isHitClipped(mx, my, rightListX, yFg, ctrlW, CONTROL_H, rightListY, rightListH)) {
                IridisUi.playClick();
                cfg.setFrameGeneration(!cfg.frameGeneration());
                IridisShaderpackMod.saveConfig();
                return true;
            }
        }

        ShaderPack activePack = IridisShaderpackMod.selectedPack();
        boolean hasPackOpts = cfg != null && cfg.shadersEnabled() && activePack != null && !activePack.options().isEmpty();
        if (hasPackOpts && IridisUi.hit(mx, my, optionsBtnX, optionsBtnY, optionsBtnW, optionsBtnH)) {
            IridisUi.playClick();
            Minecraft.getInstance().gui.setScreen(new IridisShaderOptionsScreen(this, activePack));
            return true;
        }
        if (IridisUi.hit(mx, my, reloadBtnX, reloadBtnY, reloadBtnW, reloadBtnH)) {
            IridisUi.playClick();
            this.availablePacks = IridisShaderpackMod.discoverAvailablePacks();
            IridisShaderpackMod.reloadActivePack();
            return true;
        }
        if (IridisUi.hit(mx, my, doneBtnX, doneBtnY, doneBtnW, doneBtnH)) {
            IridisUi.playClick();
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
        if (IridisUi.hit(mx, my, packListX, packListY, packListW, packListH)) {
            packScrollY = Math.clamp(packScrollY - (int) Math.round(scrollYDelta * 20.0), 0, maxPackScroll());
            return true;
        }
        if (IridisUi.hit(mx, my, rightListX, rightListY, rightListW, rightListH)) {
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

    private void openMetalFxModeDropdown(IridisShaderpackConfig cfg) {
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        boolean hasTemporal = dev == null || dev.supportsMetalFxTemporal();
        List<IridisUi.DropdownItem> items = new ArrayList<>();
        if (hasTemporal) {
            items.add(new IridisUi.DropdownItem(
                "TEMPORAL", "MetalFX Temporal",
                RhodiumUi.tr("iridis.mfx.temporal.sub", "Motion vectors + Halton jitter + reactive mask"),
                RhodiumUi.tr("rhodium.badge.rec", "Best"),
                cfg.metalFxMode() == IridisShaderpackConfig.MetalFxMode.TEMPORAL
            ));
        }
        items.add(new IridisUi.DropdownItem(
            "SPATIAL", "MetalFX Spatial",
            RhodiumUi.tr("iridis.mfx.spatial.sub", "Ultra-fast single-frame upscaler (~0.4 ms)"),
            RhodiumUi.tr("iridis.badge.fast", "Fast"),
            cfg.metalFxMode() == IridisShaderpackConfig.MetalFxMode.SPATIAL
        ));
        items.add(new IridisUi.DropdownItem(
            "OFF", RhodiumUi.tr("iridis.mfx.off", "Off (100% Native)"),
            RhodiumUi.tr("iridis.mfx.off.sub", "Full native display resolution"), null,
            cfg.metalFxMode() == IridisShaderpackConfig.MetalFxMode.OFF
        ));
        int anchorY = rightListY + mfxModeRelY - rightScrollY;
        activeDropdown = new IridisUi.DropdownOverlay(
            "mfxMode", rightListX, anchorY, ctrlW, CONTROL_H, width, height, items,
            chosen -> {
                var mode = IridisShaderpackConfig.MetalFxMode.valueOf(chosen.value());
                cfg.setMetalFxMode(mode);
                if (mode == IridisShaderpackConfig.MetalFxMode.OFF) {
                    cfg.setDynamicResolution(false);
                    cfg.setRenderScale(1.0f);
                } else if (!cfg.dynamicResolution() && cfg.renderScale() >= 0.99f) {
                    cfg.setRenderScale(0.75f);
                }
                IridisShaderpackMod.saveConfig();
            }
        );
    }

    private void openScaleDropdown(IridisShaderpackConfig cfg) {
        int fw = Math.max(1, Minecraft.getInstance().getWindow().getWidth());
        int fh = Math.max(1, Minecraft.getInstance().getWindow().getHeight());
        boolean isDyn = cfg.dynamicResolution();
        int curPct = Math.round(cfg.renderScale() * 100.0f);
        List<IridisUi.DropdownItem> items = List.of(
            new IridisUi.DropdownItem("AUTO", "Auto Dynamic",
                RhodiumUi.tr("iridis.scale.auto.sub", "Dynamically scales 50%–100% for Target FPS"), "Auto", isDyn),
            new IridisUi.DropdownItem("100", RhodiumUi.tr("iridis.scale.native", "100% Native"),
                fw + "×" + fh + " (" + RhodiumUi.tr("iridis.scale.full", "full resolution") + ")", null, !isDyn && curPct == 100),
            new IridisUi.DropdownItem("85", "85% Ultra",
                Math.round(fw * 0.85f) + "×" + Math.round(fh * 0.85f) + " → " + fw + "×" + fh, null, !isDyn && curPct == 85),
            new IridisUi.DropdownItem("75", "75% Quality",
                Math.round(fw * 0.75f) + "×" + Math.round(fh * 0.75f) + " → " + fw + "×" + fh, RhodiumUi.tr("rhodium.badge.rec", "Best"), !isDyn && curPct == 75),
            new IridisUi.DropdownItem("67", "67% Balanced",
                Math.round(fw * 0.67f) + "×" + Math.round(fh * 0.67f) + " → " + fw + "×" + fh, null, !isDyn && curPct == 67),
            new IridisUi.DropdownItem("50", "50% Performance",
                Math.round(fw * 0.50f) + "×" + Math.round(fh * 0.50f) + " → " + fw + "×" + fh, "5K", !isDyn && curPct == 50)
        );
        int anchorY = rightListY + scaleRelY - rightScrollY;
        activeDropdown = new IridisUi.DropdownOverlay(
            "scale", rightListX, anchorY, ctrlW, CONTROL_H, width, height, items,
            chosen -> {
                if ("AUTO".equals(chosen.value())) {
                    cfg.setDynamicResolution(true);
                } else {
                    cfg.setDynamicResolution(false);
                    cfg.setRenderScale(Integer.parseInt(chosen.value()) / 100.0f);
                }
                IridisShaderpackMod.saveConfig();
            }
        );
    }

    private void openTargetFpsDropdown(IridisShaderpackConfig cfg) {
        int cur = (int) Math.round(cfg.targetFps());
        List<IridisUi.DropdownItem> items = List.of(
            new IridisUi.DropdownItem("60", "60 FPS", RhodiumUi.tr("iridis.fps.60.sub", "Steady 60 Hz / maximum visual fidelity"), null, cur == 60),
            new IridisUi.DropdownItem("90", "90 FPS", RhodiumUi.tr("iridis.fps.90.sub", "Balanced target for 5K displays"), null, cur == 90),
            new IridisUi.DropdownItem("120", "120 FPS", RhodiumUi.tr("iridis.fps.120.sub", "Apple ProMotion 120 Hz target"), "ProMotion", cur == 120),
            new IridisUi.DropdownItem("144", "144 FPS", RhodiumUi.tr("iridis.fps.144.sub", "High-refresh external monitors"), null, cur == 144)
        );
        int anchorY = rightListY + targetFpsRelY - rightScrollY;
        activeDropdown = new IridisUi.DropdownOverlay(
            "targetFps", rightListX, anchorY, ctrlW, CONTROL_H, width, height, items,
            chosen -> {
                cfg.setTargetFps(Double.parseDouble(chosen.value()));
                IridisShaderpackMod.saveConfig();
            }
        );
    }

    private String buildTelemetryText() {
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        ShaderPackPipeline pipe = IridisShaderpackMod.activePipeline();
        String gpu = dev != null ? dev.getDeviceInfo().name() : "Apple Metal";
        if (pipe != null && !pipe.hasFailed() && pipe.lastWorkWidth() > 0 && pipe.lastFullWidth() > 0) {
            String res = pipe.lastWorkWidth() != pipe.lastFullWidth()
                ? pipe.lastWorkWidth() + "×" + pipe.lastWorkHeight() + "→" + pipe.lastFullWidth() + "×" + pipe.lastFullHeight()
                : pipe.lastFullWidth() + "×" + pipe.lastFullHeight();
            double gpuMs = dev != null ? dev.lastGpuTimeNs() / 1e6 : 0.0;
            String msPart = gpuMs > 0.05 ? String.format(Locale.ROOT, " · %.1f ms", gpuMs) : "";
            return gpu + " · " + res + msPart;
        }
        int fw = Minecraft.getInstance().getWindow().getWidth();
        int fh = Minecraft.getInstance().getWindow().getHeight();
        return gpu + " · " + fw + "×" + fh;
    }

    private static boolean isHitClipped(double mx, double my, int x, int y, int w, int h, int clipY, int clipH) {
        int top = Math.max(clipY, y);
        int bottom = Math.min(clipY + clipH, y + h);
        return bottom > top && IridisUi.hit(mx, my, x, top, w, bottom - top);
    }

    private static String formatMetalFxModeLabel(IridisShaderpackConfig cfg) {
        return switch (cfg.metalFxMode()) {
            case TEMPORAL -> "Temporal";
            case SPATIAL -> "Spatial";
            case OFF -> RhodiumUi.tr("rhodium.ui.off", "OFF");
        };
    }

    private static String formatScaleLabel(IridisShaderpackConfig cfg) {
        if (!cfg.metalFxEnabled()) return RhodiumUi.tr("iridis.scale.native", "100% Native");
        if (cfg.dynamicResolution()) return "Auto (" + Math.round(cfg.targetFps()) + ")";
        int pct = Math.round(cfg.renderScale() * 100.0f);
        return switch (pct) {
            case 100 -> RhodiumUi.tr("iridis.scale.native", "100% Native");
            case 85 -> "85% Ultra";
            case 75 -> "75% Quality";
            case 67 -> "67% Bal.";
            case 50 -> "50% Perf";
            default -> pct + "%";
        };
    }

    private static String buildScaleTooltip(IridisShaderpackConfig cfg) {
        int fw = Math.max(1, Minecraft.getInstance().getWindow().getWidth());
        int fh = Math.max(1, Minecraft.getInstance().getWindow().getHeight());
        if (!cfg.metalFxEnabled()) {
            return RhodiumUi.tr("iridis.scale.tip.off",
                "Full native resolution (%dx%d). Enable MetalFX Temporal or Spatial to scale render resolution.", fw, fh);
        }
        if (cfg.dynamicResolution()) {
            return RhodiumUi.tr("iridis.scale.tip.auto",
                "Dynamically adjusts internal resolution (50%–100%) to maintain %d FPS.", Math.round(cfg.targetFps()));
        }
        float s = cfg.renderScale();
        return RhodiumUi.tr("iridis.scale.tip.fixed",
            "Renders internally at %dx%d (%d%%) and upscales via hardware MetalFX to %dx%d.",
            Math.round(fw * s), Math.round(fh * s), Math.round(s * 100), fw, fh);
    }

    private static void openShaderpacksFolder() {
        Path dir = IridisShaderpackMod.shaderpacksDir();
        if (dir == null) return;
        try {
            Files.createDirectories(dir);
            new ProcessBuilder("open", dir.toAbsolutePath().toString()).start();
        } catch (Exception e) {
            IridisShaderpackMod.LOGGER.warn("Could not open shaderpacks folder: {}", e.getMessage());
        }
    }
}
