package dev.iridis.shaderpack.gui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.rhodium.gui.RhodiumUi;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.pack.ShaderLang;
import dev.iridis.shaderpack.pack.ShaderOption;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.pack.ShaderProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/**
 * Modern hierarchical Iris/OptiFine shaderpack options screen featuring real dropdown selection
 * menus for quality profiles and multi-value options (no more blind click-cycling!), crisp pill
 * toggles for booleans, right-click-to-reset, and a pinned Apply/Reset/Back footer bar.
 */
public final class IridisShaderOptionsScreen extends Screen {
    private static final int HEADER_H = 30;
    private static final int FOOTER_H = 32;
    private static final int ITEM_H = 22;
    private static final int ROW_GAP = 4;
    private static final int COL_GAP = 8;

    private enum EntryKind { PROFILE, SUBMENU, OPTION, INFO }

    private record GridEntry(
        EntryKind kind,
        String key,
        ShaderOption option,
        String label,
        String tooltip
    ) {}

    private record GridRow(GridEntry left, GridEntry right) {}

    private final Screen immediateParent;
    private final Screen rootParent;
    private final ShaderPack pack;
    private final ShaderLang lang;
    private final String submenuName;
    private final Map<String, String> workingOverrides;
    private final Map<String, String> initialSnapshot;

    private ShaderProperties activeProps;
    private List<GridRow> rows = List.of();
    private int scrollY = 0;
    private IridisUi.DropdownOverlay activeDropdown;

    // Layout geometry
    private int gridX, gridY, gridW, gridH;
    private int backBtnX, backBtnY, backBtnW, backBtnH;
    private int resetBtnX, resetBtnY, resetBtnW, resetBtnH;
    private int applyBtnX, applyBtnY, applyBtnW, applyBtnH;

    public IridisShaderOptionsScreen(Screen parent, ShaderPack pack) {
        this(
            parent,
            parent,
            pack,
            pack.loadLang(Minecraft.getInstance().options != null ? Minecraft.getInstance().options.languageCode : "en_us"),
            null,
            new LinkedHashMap<>(IridisShaderpackMod.selectedPackOptions()),
            new LinkedHashMap<>(IridisShaderpackMod.selectedPackOptions())
        );
    }

    private IridisShaderOptionsScreen(
        Screen immediateParent,
        Screen rootParent,
        ShaderPack pack,
        ShaderLang lang,
        String submenuName,
        Map<String, String> workingOverrides,
        Map<String, String> initialSnapshot
    ) {
        super(Component.literal(buildTitleString(pack, lang, submenuName)));
        this.immediateParent = immediateParent;
        this.rootParent = rootParent;
        this.pack = pack;
        this.lang = lang;
        this.submenuName = submenuName;
        this.workingOverrides = workingOverrides;
        this.initialSnapshot = initialSnapshot;
    }

    private static String buildTitleString(ShaderPack pack, ShaderLang lang, String submenuName) {
        String cleanPack = pack.name().endsWith(".zip") ? pack.name().substring(0, pack.name().length() - 4) : pack.name();
        if (submenuName == null || submenuName.isEmpty()) {
            return cleanPack + " — " + RhodiumUi.tr("iridis.opts.title", "Shader Options");
        }
        return cleanPack + " › " + lang.screenTitle(submenuName);
    }

    @Override
    protected void init() {
        this.activeDropdown = null;
        rebuildEntries();
        computeLayout();
    }

    private void rebuildEntries() {
        ShaderProperties props = pack.evaluateProperties(workingOverrides);
        this.activeProps = props;
        List<GridRow> built = new ArrayList<>();

        if (props.hasScreenHierarchy()) {
            List<String> tokens = props.screenElements(submenuName);
            if (!tokens.isEmpty()) {
                List<GridEntry> group = new ArrayList<>();
                boolean prevEmpty = false;
                for (String tok : tokens) {
                    if ("<empty>".equalsIgnoreCase(tok)) {
                        flushGroup(built, group);
                        prevEmpty = true;
                        continue;
                    }
                    if ("*".equals(tok)) {
                        Set<String> placed = collectPlacedOptionNames(props);
                        for (ShaderOption opt : pack.options().values()) {
                            if (!placed.contains(opt.name())) {
                                group.add(makeOptionEntry(opt));
                            }
                        }
                        continue;
                    }
                    if (prevEmpty && !group.isEmpty()) {
                        flushGroup(built, group);
                    }
                    prevEmpty = false;

                    if ("<profile>".equalsIgnoreCase(tok)) {
                        if (!props.profiles().isEmpty()) {
                            group.add(new GridEntry(
                                EntryKind.PROFILE, "<profile>", null,
                                RhodiumUi.tr("iridis.opts.profile", "Quality Profile"),
                                lang.profileComment() != null ? lang.profileComment()
                                    : RhodiumUi.tr("iridis.opts.profile.tip", "Selects a quality/performance preset directly.")
                            ));
                        }
                    } else if (tok.startsWith("[") && tok.endsWith("]") && tok.length() > 2) {
                        String sub = tok.substring(1, tok.length() - 1);
                        group.add(new GridEntry(
                            EntryKind.SUBMENU, sub, null, lang.screenTitle(sub), lang.screenComment(sub)
                        ));
                    } else {
                        ShaderOption opt = pack.options().get(tok);
                        if (opt != null) {
                            group.add(makeOptionEntry(opt));
                        } else if (lang.raw("option." + tok) != null) {
                            group.add(new GridEntry(
                                EntryKind.INFO, tok, null, lang.optionLabel(tok), lang.optionComment(tok)
                            ));
                        }
                    }
                }
                flushGroup(built, group);
                this.rows = built;
                return;
            }
        }

        // Fallback layout when pack does not define screen.* hierarchy
        if (!props.profiles().isEmpty()) {
            built.add(new GridRow(
                new GridEntry(EntryKind.PROFILE, "<profile>", null,
                    RhodiumUi.tr("iridis.opts.profile", "Quality Profile"), lang.profileComment()),
                null
            ));
        }
        List<GridEntry> all = new ArrayList<>();
        for (ShaderOption opt : pack.options().values()) {
            all.add(makeOptionEntry(opt));
        }
        flushGroup(built, all);
        this.rows = built;
    }

    private GridEntry makeOptionEntry(ShaderOption opt) {
        String tip = lang.optionComment(opt.name());
        if (tip == null && opt.comment() != null && !opt.comment().isBlank() && !opt.comment().startsWith("[")) {
            tip = opt.comment();
        }
        String resetHint = RhodiumUi.tr("iridis.opts.rc_reset", "Right-click resets to default.");
        return new GridEntry(EntryKind.OPTION, opt.name(), opt, lang.optionLabel(opt.name()),
            tip != null ? (tip + "\n" + resetHint) : resetHint);
    }

    private static void flushGroup(List<GridRow> out, List<GridEntry> group) {
        for (int i = 0; i < group.size(); i += 2) {
            GridEntry left = group.get(i);
            GridEntry right = (i + 1 < group.size()) ? group.get(i + 1) : null;
            out.add(new GridRow(left, right));
        }
        group.clear();
    }

    private void computeLayout() {
        int margin = Math.max(14, Math.min(28, width / 22));
        gridW = Math.min(720, width - margin * 2);
        gridX = (width - gridW) / 2;
        gridY = HEADER_H + 10;
        gridH = Math.max(120, height - HEADER_H - FOOTER_H - 20);

        boolean isRoot = submenuName == null || submenuName.isEmpty();
        int btnH = 22;
        int btnY = height - FOOTER_H + (FOOTER_H - btnH) / 2;
        backBtnW = 92;
        resetBtnW = isRoot ? 104 : 0;
        applyBtnW = 128;
        int totalW = backBtnW + (isRoot ? resetBtnW + 8 : 0) + applyBtnW + 8;
        int startX = (width - totalW) / 2;

        backBtnX = startX;
        backBtnY = btnY;
        backBtnH = btnH;
        if (isRoot) {
            resetBtnX = backBtnX + backBtnW + 8;
            resetBtnY = btnY;
            resetBtnH = btnH;
            applyBtnX = resetBtnX + resetBtnW + 8;
        } else {
            applyBtnX = backBtnX + backBtnW + 8;
        }
        applyBtnY = btnY;
        applyBtnH = btnH;

        scrollY = Math.clamp(scrollY, 0, maxScroll());
    }

    private int contentHeight() {
        int n = rows.size();
        return n * ITEM_H + Math.max(0, n - 1) * ROW_GAP;
    }

    private int maxScroll() {
        return Math.max(0, contentHeight() - (gridH - 16));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        computeLayout();
        IridisUi.drawBackdrop(g, width, height);

        int mx = activeDropdown == null ? g.mouseX() : -1000;
        int my = activeDropdown == null ? g.mouseY() : -1000;
        String hoveredTooltip = null;

        // ---- Header ----
        g.fill(0, 0, width, HEADER_H, IridisUi.HEADER_BG);
        g.fill(0, HEADER_H - 1, width, HEADER_H, IridisUi.BORDER);

        String cleanPack = pack.name().endsWith(".zip") ? pack.name().substring(0, pack.name().length() - 4) : pack.name();
        boolean isRoot = submenuName == null || submenuName.isEmpty();
        String crumb = isRoot
            ? cleanPack + " — " + RhodiumUi.tr("iridis.opts.short", "Options")
            : (cleanPack + " › " + lang.screenTitle(submenuName));
        g.text(font, IridisUi.truncate(font, crumb, gridW - 120), gridX, 11, IridisUi.TEXT_PRIMARY, false);

        int diffCount = countPendingChanges();
        if (diffCount > 0) {
            String badge = diffCount == 1
                ? RhodiumUi.tr("iridis.opts.change_one", "1 change")
                : RhodiumUi.tr("iridis.opts.change_many", "%d changes", diffCount);
            int bw = font.width(badge) + 10;
            IridisUi.drawBadge(g, font, gridX + gridW - bw, 9, badge, 0xFF3B2E12, IridisUi.WARN);
        } else {
            String hint = RhodiumUi.tr("iridis.opts.rc_short", "Right-click = Default");
            int hw = font.width(hint);
            if (gridW - hw > font.width(crumb) + 16) {
                g.text(font, hint, gridX + gridW - hw, 11, IridisUi.TEXT_MUTED, false);
            }
        }

        // ---- Main Scrollable Panel ----
        IridisUi.drawPanel(g, gridX, gridY, gridW, gridH, IridisUi.PANEL_BG, IridisUi.BORDER);
        int innerX = gridX + 10;
        int innerY = gridY + 8;
        int innerH = gridH - 16;
        boolean hasScroll = maxScroll() > 0;
        int innerW = gridW - 20 - (hasScroll ? 7 : 0);
        int colW = (innerW - COL_GAP) / 2;

        g.enableScissor(innerX, innerY, innerX + innerW + (hasScroll ? 7 : 0), innerY + innerH);
        for (int r = 0; r < rows.size(); r++) {
            int ry = innerY + r * (ITEM_H + ROW_GAP) - scrollY;
            if (ry + ITEM_H < innerY || ry > innerY + innerH) continue;
            GridRow row = rows.get(r);
            if (row.right() == null) {
                boolean hov = isHitInScroll(mx, my, innerX, ry, innerW, ITEM_H, innerY, innerH);
                renderEntry(g, row.left(), innerX, ry, innerW, ITEM_H, hov);
                if (hov && row.left().tooltip() != null) hoveredTooltip = row.left().tooltip();
            } else {
                boolean hovL = isHitInScroll(mx, my, innerX, ry, colW, ITEM_H, innerY, innerH);
                renderEntry(g, row.left(), innerX, ry, colW, ITEM_H, hovL);
                if (hovL && row.left().tooltip() != null) hoveredTooltip = row.left().tooltip();

                int rx = innerX + colW + COL_GAP;
                boolean hovR = isHitInScroll(mx, my, rx, ry, colW, ITEM_H, innerY, innerH);
                renderEntry(g, row.right(), rx, ry, colW, ITEM_H, hovR);
                if (hovR && row.right().tooltip() != null) hoveredTooltip = row.right().tooltip();
            }
        }
        g.disableScissor();

        if (hasScroll) {
            IridisUi.drawScrollbar(g, gridX + gridW - 7, innerY, innerH, contentHeight(), scrollY);
        }

        // ---- Footer ----
        g.fill(0, height - FOOTER_H, width, height, IridisUi.FOOTER_BG);
        g.fill(0, height - FOOTER_H, width, height - FOOTER_H + 1, IridisUi.BORDER);

        boolean dirty = hasPendingChanges();
        boolean hovBack = IridisUi.hit(mx, my, backBtnX, backBtnY, backBtnW, backBtnH);
        boolean hovApply = IridisUi.hit(mx, my, applyBtnX, applyBtnY, applyBtnW, applyBtnH);

        IridisUi.drawActionButton(g, font, backBtnX, backBtnY, backBtnW, backBtnH,
            isRoot ? RhodiumUi.tr("iridis.btn.cancel", "Cancel") : RhodiumUi.tr("iridis.btn.back", "‹ Back"),
            hovBack, true, IridisUi.ButtonTone.NEUTRAL);
        if (isRoot) {
            boolean hovReset = IridisUi.hit(mx, my, resetBtnX, resetBtnY, resetBtnW, resetBtnH);
            IridisUi.drawActionButton(g, font, resetBtnX, resetBtnY, resetBtnW, resetBtnH,
                RhodiumUi.tr("iridis.btn.reset", "Reset"), hovReset, !workingOverrides.isEmpty(), IridisUi.ButtonTone.NEUTRAL);
            if (hovReset) {
                hoveredTooltip = RhodiumUi.tr("iridis.btn.reset.tip",
                    "Resets all options to shaderpack defaults (confirm with Apply).");
            }
        }
        String applyLbl = RhodiumUi.tr("iridis.btn.apply", "Apply");
        IridisUi.drawActionButton(g, font, applyBtnX, applyBtnY, applyBtnW, applyBtnH,
            dirty ? (applyLbl + " ✓") : applyLbl, hovApply, dirty,
            dirty ? IridisUi.ButtonTone.SUCCESS : IridisUi.ButtonTone.NEUTRAL);

        if (activeDropdown != null) {
            activeDropdown.render(g, font);
        } else if (hoveredTooltip != null) {
            IridisUi.drawTooltip(g, font, hoveredTooltip, g.mouseX(), g.mouseY());
        }
    }

    private void renderEntry(GuiGraphicsExtractor g, GridEntry e, int x, int y, int w, int h, boolean hovered) {
        switch (e.kind()) {
            case PROFILE -> {
                String active = activeProps != null ? activeProps.detectActiveProfile(pack.options(), workingOverrides) : null;
                boolean open = activeDropdown != null && "<profile>".equals(activeDropdown.id());
                IridisUi.drawDropdownTrigger(g, font, x, y, w, h,
                    e.label(), lang.profileLabel(active), active == null, open, hovered, true);
            }
            case SUBMENU -> {
                int bg = hovered ? IridisUi.CARD_HOVER : IridisUi.CARD_BG;
                int border = hovered ? IridisUi.BORDER_ACCENT : IridisUi.BORDER;
                IridisUi.drawPanel(g, x, y, w, h, bg, border);
                g.fill(x + 1, y + 1, x + 3, y + h - 1, hovered ? IridisUi.ACCENT : 0xFF284B63);
                int ty = y + (h - font.lineHeight) / 2 + 1;
                g.text(font, "›", x + w - 12, ty, hovered ? IridisUi.ACCENT : IridisUi.TEXT_SECONDARY, false);
                g.text(font, IridisUi.truncate(font, e.label(), w - 26), x + 10, ty, IridisUi.TEXT_PRIMARY, false);
            }
            case INFO -> {
                IridisUi.drawPanel(g, x, y, w, h, 0xA8121926, 0xFF1F2A3C);
                int ty = y + (h - font.lineHeight) / 2 + 1;
                g.text(font, IridisUi.truncate(font, e.label(), w - 20), x + 10, ty, IridisUi.TEXT_SECONDARY, false);
            }
            case OPTION -> {
                ShaderOption opt = e.option();
                String cur = workingOverrides.getOrDefault(opt.name(), opt.defaultValue());
                boolean modified = workingOverrides.containsKey(opt.name()) && !cur.equals(opt.defaultValue());
                if (isBooleanOption(opt)) {
                    boolean on = "true".equalsIgnoreCase(cur);
                    IridisUi.drawTogglePill(g, font, x, y, w, h,
                        (modified ? "• " : "") + e.label(), null, on, hovered, true);
                } else if (opt.allowedValues().size() >= 2) {
                    boolean open = activeDropdown != null && opt.name().equals(activeDropdown.id());
                    String valLabel = stripFormatting(lang.valueLabel(opt, cur));
                    IridisUi.drawDropdownTrigger(g, font, x, y, w, h,
                        e.label(), valLabel, modified, open, hovered, true);
                } else {
                    IridisUi.drawPanel(g, x, y, w, h, IridisUi.CARD_DISABLED, 0xFF1F2736);
                    int ty = y + (h - font.lineHeight) / 2 + 1;
                    g.text(font, IridisUi.truncate(font, e.label(), w - 18), x + 10, ty, IridisUi.TEXT_MUTED, false);
                }
            }
        }
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (activeDropdown != null) {
            activeDropdown.mouseClicked(event);
            activeDropdown = null;
            return true;
        }

        double mx = event.x();
        double my = event.y();
        boolean isRoot = submenuName == null || submenuName.isEmpty();

        if (event.isLeftMouse()) {
            if (IridisUi.hit(mx, my, backBtnX, backBtnY, backBtnW, backBtnH)) {
                IridisUi.playClick();
                this.onClose();
                return true;
            }
            if (isRoot && !workingOverrides.isEmpty() && IridisUi.hit(mx, my, resetBtnX, resetBtnY, resetBtnW, resetBtnH)) {
                IridisUi.playClick();
                workingOverrides.clear();
                rebuildEntries();
                return true;
            }
            if (hasPendingChanges() && IridisUi.hit(mx, my, applyBtnX, applyBtnY, applyBtnW, applyBtnH)) {
                IridisUi.playClick();
                IridisShaderpackMod.setPackOptionOverrides(workingOverrides);
                Minecraft.getInstance().gui.setScreen(rootParent);
                return true;
            }
        }

        // Grid hit-test
        int innerX = gridX + 10;
        int innerY = gridY + 8;
        int innerH = gridH - 16;
        boolean hasScroll = maxScroll() > 0;
        int innerW = gridW - 20 - (hasScroll ? 7 : 0);
        int colW = (innerW - COL_GAP) / 2;

        if (IridisUi.hit(mx, my, innerX, innerY, innerW, innerH)) {
            int relY = (int) (my - innerY + scrollY);
            int stride = ITEM_H + ROW_GAP;
            int r = relY / stride;
            if (r >= 0 && r < rows.size() && (relY % stride) < ITEM_H) {
                int ry = innerY + r * stride - scrollY;
                GridRow row = rows.get(r);
                GridEntry target = null;
                int tx = innerX;
                int tw = innerW;
                if (row.right() == null) {
                    target = row.left();
                } else if (mx < innerX + colW) {
                    target = row.left();
                    tw = colW;
                } else if (mx >= innerX + colW + COL_GAP) {
                    target = row.right();
                    tx = innerX + colW + COL_GAP;
                    tw = colW;
                }
                if (target != null) {
                    return handleEntryClick(target, tx, ry, tw, ITEM_H, event.isRightMouse());
                }
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    private boolean handleEntryClick(GridEntry e, int x, int y, int w, int h, boolean rightClick) {
        switch (e.kind()) {
            case PROFILE -> {
                if (rightClick || activeProps == null) return true;
                IridisUi.playClick();
                openProfileDropdown(x, y, w, h);
                return true;
            }
            case SUBMENU -> {
                if (rightClick) return true;
                IridisUi.playClick();
                Minecraft.getInstance().gui.setScreen(new IridisShaderOptionsScreen(
                    this, rootParent, pack, lang, e.key(), workingOverrides, initialSnapshot
                ));
                return true;
            }
            case OPTION -> {
                ShaderOption opt = e.option();
                if (rightClick) {
                    if (workingOverrides.remove(opt.name()) != null) {
                        IridisUi.playClick();
                    }
                    return true;
                }
                if (isBooleanOption(opt)) {
                    IridisUi.playClick();
                    String cur = workingOverrides.getOrDefault(opt.name(), opt.defaultValue());
                    String next = "true".equalsIgnoreCase(cur) ? "false" : "true";
                    setOptionValue(opt, next);
                    return true;
                }
                if (opt.allowedValues().size() >= 2) {
                    IridisUi.playClick();
                    openOptionDropdown(opt, x, y, w, h);
                    return true;
                }
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private void openProfileDropdown(int ax, int ay, int aw, int ah) {
        List<String> names = activeProps.profileNames();
        String active = activeProps.detectActiveProfile(pack.options(), workingOverrides);
        List<IridisUi.DropdownItem> items = new ArrayList<>();
        for (String name : names) {
            boolean sel = name.equals(active);
            items.add(new IridisUi.DropdownItem(
                name, stripFormatting(lang.profileLabel(name)), null,
                sel ? RhodiumUi.tr("iridis.badge.active", "Active") : null, sel
            ));
        }
        activeDropdown = new IridisUi.DropdownOverlay(
            "<profile>", ax, ay, aw, ah, width, height, items,
            chosen -> applyProfile(chosen.value())
        );
    }

    private void applyProfile(String profileName) {
        Map<String, String> vals = activeProps.profiles().get(profileName);
        if (vals == null) return;
        for (Map<String, String> pMap : activeProps.profiles().values()) {
            for (String pKey : pMap.keySet()) {
                workingOverrides.remove(pKey);
            }
        }
        for (var kv : vals.entrySet()) {
            ShaderOption opt = pack.options().get(kv.getKey());
            if (opt != null && kv.getValue().equals(opt.defaultValue())) {
                workingOverrides.remove(kv.getKey());
            } else {
                workingOverrides.put(kv.getKey(), kv.getValue());
            }
        }
        rebuildEntries();
    }

    private void openOptionDropdown(ShaderOption opt, int ax, int ay, int aw, int ah) {
        String cur = workingOverrides.getOrDefault(opt.name(), opt.defaultValue());
        List<IridisUi.DropdownItem> items = new ArrayList<>();
        for (String val : opt.allowedValues()) {
            boolean sel = val.equals(cur);
            boolean isDef = val.equals(opt.defaultValue());
            String lbl = stripFormatting(lang.valueLabel(opt, val));
            if (lbl.isEmpty()) lbl = val;
            items.add(new IridisUi.DropdownItem(val, lbl, null,
                isDef ? RhodiumUi.tr("iridis.badge.default", "Default") : null, sel));
        }
        activeDropdown = new IridisUi.DropdownOverlay(
            opt.name(), ax, ay, aw, ah, width, height, items,
            chosen -> setOptionValue(opt, chosen.value())
        );
    }

    private void setOptionValue(ShaderOption opt, String next) {
        if (next.equals(opt.defaultValue())) {
            workingOverrides.remove(opt.name());
        } else {
            workingOverrides.put(opt.name(), next);
        }
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double scrollX, double scrollYDelta) {
        if (activeDropdown != null) {
            return activeDropdown.mouseScrolled(mx, my, scrollYDelta);
        }
        if (IridisUi.hit(mx, my, gridX, gridY, gridW, gridH)) {
            scrollY = Math.clamp(scrollY - (int) Math.round(scrollYDelta * 24.0), 0, maxScroll());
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
        Minecraft.getInstance().gui.setScreen(immediateParent);
    }

    private boolean hasPendingChanges() {
        return !workingOverrides.equals(initialSnapshot);
    }

    private int countPendingChanges() {
        int c = 0;
        for (var e : workingOverrides.entrySet()) {
            if (!e.getValue().equals(initialSnapshot.get(e.getKey()))) c++;
        }
        for (String k : initialSnapshot.keySet()) {
            if (!workingOverrides.containsKey(k)) c++;
        }
        return c;
    }

    private static boolean isBooleanOption(ShaderOption opt) {
        return opt.kind() == ShaderOption.Kind.BOOLEAN_DEFINE;
    }

    private static boolean isHitInScroll(double mx, double my, int x, int y, int w, int h, int clipY, int clipH) {
        int top = Math.max(clipY, y);
        int bottom = Math.min(clipY + clipH, y + h);
        return bottom > top && IridisUi.hit(mx, my, x, top, w, bottom - top);
    }

    private static String stripFormatting(String s) {
        if (s == null || s.indexOf('§') < 0) return s == null ? "" : s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '§' && i + 1 < s.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static Set<String> collectPlacedOptionNames(ShaderProperties props) {
        Set<String> placed = new java.util.HashSet<>();
        for (var e : props.rawProperties().entrySet()) {
            String k = e.getKey();
            if ("screen".equals(k) || k.startsWith("screen.")) {
                for (String t : e.getValue().strip().split("\\s+")) {
                    if (!t.isEmpty() && !t.startsWith("[") && !t.startsWith("<") && !"*".equals(t)) {
                        placed.add(t);
                    }
                }
            }
        }
        return placed;
    }
}
