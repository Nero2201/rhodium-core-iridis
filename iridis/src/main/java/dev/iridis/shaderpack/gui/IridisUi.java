package dev.iridis.shaderpack.gui;

import com.mojang.blaze3d.platform.InputConstants;
import dev.rhodium.gui.RhodiumUi;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * Clean dark-translucent Apple-inspired UI components and floating dropdown selection menus for
 * Iridis screens (built natively on Minecraft 26.4 {@link GuiGraphicsExtractor}).
 */
public final class IridisUi {
    // Palette — cohesive dark slate + subtle sky-cyan accent
    public static final int BACKDROP_TOP     = 0xC80B0F17;
    public static final int BACKDROP_BOTTOM  = 0xD8090D14;
    public static final int HEADER_BG        = 0xE60E141F;
    public static final int FOOTER_BG        = 0xE60E141F;
    public static final int PANEL_BG         = 0xD4121824;
    public static final int CARD_BG          = 0xE0171F2E;
    public static final int CARD_HOVER       = 0xEB1F2B40;
    public static final int CARD_SELECTED    = 0xE8132B3C;
    public static final int CARD_DISABLED    = 0x99111621;

    public static final int POPUP_SHADOW     = 0x88000000;
    public static final int POPUP_BG         = 0xFA121926;
    public static final int POPUP_HOVER      = 0xFF1F2D45;
    public static final int POPUP_SELECTED   = 0xFF163247;

    public static final int BORDER           = 0xFF283449;
    public static final int BORDER_HOVER     = 0xFF476085;
    public static final int BORDER_ACCENT    = 0xFF38BDF8;
    public static final int BORDER_SUCCESS   = 0xFF34D399;
    public static final int DIVIDER          = 0x66334155;

    public static final int ACCENT           = 0xFF38BDF8;
    public static final int ACCENT_BG        = 0xFF0E4466;
    public static final int ACCENT_BG_HOVER  = 0xFF155B85;
    public static final int SUCCESS          = 0xFF4ADE80;
    public static final int SUCCESS_BG       = 0xFF14472D;
    public static final int SUCCESS_BG_HOVER = 0xFF1B5E3C;
    public static final int WARN             = 0xFFFBBF24;
    public static final int TEXT_PRIMARY     = 0xFFF1F5F9;
    public static final int TEXT_SECONDARY   = 0xFF94A3B8;
    public static final int TEXT_MUTED       = 0xFF64748B;

    private IridisUi() {}

    public static void playClick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getSoundManager() != null) {
            AbstractWidget.playButtonClickSound(mc.getSoundManager());
        }
    }

    public static boolean hit(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    public static String truncate(Font font, String text, int maxWidth) {
        if (text == null || text.isEmpty() || maxWidth <= 6) return "";
        if (font.width(text) <= maxWidth) return text;
        String ellipsis = "…";
        int ew = font.width(ellipsis);
        return font.plainSubstrByWidth(text, Math.max(0, maxWidth - ew)) + ellipsis;
    }

    public static void drawBackdrop(GuiGraphicsExtractor g, int width, int height) {
        g.fillGradient(0, 0, width, height, BACKDROP_TOP, BACKDROP_BOTTOM);
    }

    public static void drawPanel(GuiGraphicsExtractor g, int x, int y, int w, int h, int bg, int border) {
        g.fill(x, y, x + w, y + h, bg);
        g.outline(x, y, w, h, border);
    }

    public static void drawSectionHeader(GuiGraphicsExtractor g, Font font, int x, int y, int w, String title, String rightMeta) {
        g.text(font, title, x, y, ACCENT, false);
        if (rightMeta != null && !rightMeta.isEmpty()) {
            int rw = font.width(rightMeta);
            g.text(font, rightMeta, x + w - rw, y, TEXT_MUTED, false);
        }
        g.fill(x, y + 12, x + w, y + 13, DIVIDER);
    }

    public static void drawActionButton(
        GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
        String label, boolean hovered, boolean enabled, ButtonTone tone
    ) {
        int bg;
        int border;
        int fg;
        if (!enabled) {
            bg = CARD_DISABLED;
            border = 0xFF1F2736;
            fg = TEXT_MUTED;
        } else {
            switch (tone) {
                case PRIMARY -> {
                    bg = hovered ? ACCENT_BG_HOVER : ACCENT_BG;
                    border = hovered ? 0xFF7DD3FC : BORDER_ACCENT;
                    fg = TEXT_PRIMARY;
                }
                case SUCCESS -> {
                    bg = hovered ? SUCCESS_BG_HOVER : SUCCESS_BG;
                    border = hovered ? 0xFF6EE7B7 : BORDER_SUCCESS;
                    fg = TEXT_PRIMARY;
                }
                default -> {
                    bg = hovered ? CARD_HOVER : CARD_BG;
                    border = hovered ? BORDER_HOVER : BORDER;
                    fg = TEXT_PRIMARY;
                }
            }
        }
        drawPanel(g, x, y, w, h, bg, border);
        String fit = truncate(font, label, w - 12);
        int tx = x + (w - font.width(fit)) / 2;
        int ty = y + (h - font.lineHeight) / 2 + 1;
        g.text(font, fit, tx, ty, fg, false);
    }

    public enum ButtonTone {
        NEUTRAL,
        PRIMARY,
        SUCCESS
    }

    public static void drawTogglePill(
        GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
        String label, String subtitle, boolean on, boolean hovered, boolean enabled
    ) {
        int bg = !enabled ? CARD_DISABLED : (hovered ? CARD_HOVER : CARD_BG);
        int border = !enabled ? 0xFF1F2736 : (hovered ? BORDER_HOVER : BORDER);
        drawPanel(g, x, y, w, h, bg, border);

        int pillW = 30;
        int pillH = 12;
        int pillX = x + w - pillW - 7;
        int pillY = y + (h - pillH) / 2;

        int pillBg = !enabled ? 0xFF1E2430 : (on ? 0xFF15803D : 0xFF2B3548);
        int pillBorder = !enabled ? 0xFF2B3240 : (on ? SUCCESS : 0xFF475569);
        drawPanel(g, pillX, pillY, pillW, pillH, pillBg, pillBorder);

        int knobSize = 8;
        int knobX = on ? (pillX + pillW - knobSize - 2) : (pillX + 2);
        int knobY = pillY + 2;
        g.fill(knobX, knobY, knobX + knobSize, knobY + knobSize, enabled ? TEXT_PRIMARY : TEXT_MUTED);

        String stateText = on ? RhodiumUi.tr("rhodium.ui.on", "ON") : RhodiumUi.tr("rhodium.ui.off", "OFF");
        int stateW = font.width(stateText);
        g.text(font, stateText, pillX - stateW - 5, y + (h - font.lineHeight) / 2 + 1,
            !enabled ? TEXT_MUTED : (on ? SUCCESS : TEXT_SECONDARY), false);

        int textMaxW = Math.max(20, (pillX - stateW - 12) - (x + 8));
        if (subtitle != null && !subtitle.isEmpty() && h >= 28) {
            g.text(font, truncate(font, label, textMaxW), x + 8, y + 4, enabled ? TEXT_PRIMARY : TEXT_MUTED, false);
            g.text(font, truncate(font, subtitle, textMaxW), x + 8, y + 15, TEXT_MUTED, false);
        } else {
            g.text(font, truncate(font, label, textMaxW), x + 8, y + (h - font.lineHeight) / 2 + 1,
                enabled ? TEXT_PRIMARY : TEXT_MUTED, false);
        }
    }

    public static void drawDropdownTrigger(
        GuiGraphicsExtractor g, Font font, int x, int y, int w, int h,
        String label, String currentValue, boolean modified, boolean open, boolean hovered, boolean enabled
    ) {
        int bg = !enabled ? CARD_DISABLED : (open ? CARD_SELECTED : (hovered ? CARD_HOVER : CARD_BG));
        int border = !enabled ? 0xFF1F2736 : (open ? BORDER_ACCENT : (hovered ? BORDER_HOVER : BORDER));
        drawPanel(g, x, y, w, h, bg, border);
        if (open && enabled) {
            g.fill(x + 1, y + 1, x + 3, y + h - 1, ACCENT);
        }

        String chevron = open ? "▴" : "▾";
        int chevW = font.width(chevron);
        int rightEdge = x + w - 7;
        int textY = y + (h - font.lineHeight) / 2 + 1;
        g.text(font, chevron, rightEdge - chevW, textY, enabled ? (open ? ACCENT : TEXT_SECONDARY) : TEXT_MUTED, false);

        int innerAvail = Math.max(40, (rightEdge - chevW - 5) - (x + 8));
        int lblFull = font.width(label);
        int maxValW = Math.max(44, Math.min((int) (innerAvail * 0.56f), innerAvail - Math.min(lblFull, innerAvail / 2) - 6));
        String valStr = truncate(font, currentValue != null ? currentValue : "", maxValW);
        int valW = font.width(valStr);
        int valX = rightEdge - chevW - 5 - valW;
        int valColor = !enabled ? TEXT_MUTED : (modified ? WARN : ACCENT);
        g.text(font, valStr, valX, textY, valColor, false);

        int maxLabelW = Math.max(20, valX - (x + 8) - 6);
        String lblStr = truncate(font, label, maxLabelW);
        int lblColor = !enabled ? TEXT_MUTED : (modified ? WARN : TEXT_PRIMARY);
        g.text(font, lblStr, x + 8, textY, lblColor, false);
    }

    public static void drawBadge(GuiGraphicsExtractor g, Font font, int x, int y, String text, int bg, int fg) {
        int w = font.width(text) + 10;
        int h = 13;
        g.fill(x, y, x + w, y + h, bg);
        g.outline(x, y, w, h, fg & 0x66FFFFFF);
        g.text(font, text, x + 5, y + 3, fg, false);
    }

    public static void drawTooltip(GuiGraphicsExtractor g, Font font, String tooltip, int mx, int my) {
        if (tooltip == null || tooltip.isBlank()) return;
        List<FormattedCharSequence> lines = font.split(Component.literal(tooltip), 240);
        if (!lines.isEmpty()) {
            g.setTooltipForNextFrame(font, lines, mx, my);
        }
    }

    public static void drawScrollbar(
        GuiGraphicsExtractor g, int trackX, int trackY, int trackH, int contentH, int scrollOffset
    ) {
        if (contentH <= trackH || trackH <= 8) return;
        g.fill(trackX, trackY, trackX + 3, trackY + trackH, 0x44334155);
        int thumbH = Math.max(18, (int) ((long) trackH * trackH / contentH));
        int maxScroll = Math.max(1, contentH - trackH);
        int thumbY = trackY + (int) ((long) (trackH - thumbH) * Math.clamp(scrollOffset, 0, maxScroll) / maxScroll);
        g.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, 0xCC64748B);
    }

    /**
     * Single selectable choice inside a {@link DropdownOverlay}.
     */
    public record DropdownItem(
        String value,
        String label,
        String subtitle,
        String badge,
        boolean selected
    ) {
        public DropdownItem(String value, String label, boolean selected) {
            this(value, label, null, null, selected);
        }
    }

    /**
     * Floating, scrollable dropdown selection popup rendered above all screen widgets via
     * {@link GuiGraphicsExtractor#nextStratum()}.
     */
    public static final class DropdownOverlay {
        private final String id;
        private final List<DropdownItem> items;
        private final Consumer<DropdownItem> onSelect;
        private final int x;
        private final int y;
        private final int width;
        private final int height;
        private final int itemHeight;
        private final int contentHeight;
        private int scrollY;

        public DropdownOverlay(
            String id,
            int anchorX,
            int anchorY,
            int anchorW,
            int anchorH,
            int screenW,
            int screenH,
            List<DropdownItem> items,
            Consumer<DropdownItem> onSelect
        ) {
            this.id = id;
            this.items = items;
            this.onSelect = onSelect;
            boolean hasSub = items.stream().anyMatch(i -> i.subtitle() != null && !i.subtitle().isEmpty());
            this.itemHeight = hasSub ? 25 : 18;
            this.contentHeight = items.size() * itemHeight;

            int desiredW = Math.max(anchorW, hasSub ? 205 : 165);
            int maxW = Math.max(120, screenW - 16);
            this.width = Math.min(desiredW, maxW);
            this.x = Math.clamp(anchorX, 8, Math.max(8, screenW - this.width - 8));

            int spaceBelow = screenH - (anchorY + anchorH) - 10;
            int spaceAbove = anchorY - 10;
            int maxPopupH = Math.min(185, Math.max(spaceBelow, spaceAbove));
            this.height = Math.max(itemHeight + 6, Math.min(contentHeight + 6, Math.max(itemHeight + 6, maxPopupH)));

            if (spaceBelow >= this.height || spaceBelow >= spaceAbove) {
                this.y = Math.min(anchorY + anchorH + 3, Math.max(8, screenH - this.height - 8));
            } else {
                this.y = Math.max(8, anchorY - this.height - 3);
            }

            // Auto-scroll so the currently selected item is visible immediately on open.
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).selected()) {
                    int itemTop = i * itemHeight;
                    int viewH = this.height - 6;
                    if (itemTop + itemHeight > viewH) {
                        this.scrollY = Math.min(maxScroll(), Math.max(0, itemTop - viewH / 2 + itemHeight / 2));
                    }
                    break;
                }
            }
        }

        public String id() {
            return id;
        }

        private int maxScroll() {
            return Math.max(0, contentHeight - (height - 6));
        }

        public void render(GuiGraphicsExtractor g, Font font) {
            g.nextStratum();
            int mx = g.mouseX();
            int my = g.mouseY();

            // Subtle drop shadow + crisp dark popup frame
            g.fill(x + 3, y + 4, x + width + 3, y + height + 4, POPUP_SHADOW);
            drawPanel(g, x, y, width, height, POPUP_BG, BORDER_ACCENT);

            int innerX = x + 3;
            int innerY = y + 3;
            int innerW = width - 6;
            int innerH = height - 6;
            boolean hasScroll = maxScroll() > 0;
            int rowW = hasScroll ? innerW - 6 : innerW;

            g.enableScissor(innerX, innerY, innerX + innerW, innerY + innerH);
            for (int i = 0; i < items.size(); i++) {
                int ry = innerY + i * itemHeight - scrollY;
                if (ry + itemHeight < innerY || ry > innerY + innerH) continue;
                DropdownItem item = items.get(i);
                boolean hov = hit(mx, my, innerX, Math.max(innerY, ry), rowW,
                    Math.min(innerY + innerH, ry + itemHeight) - Math.max(innerY, ry));

                int rowBg = item.selected() ? (hov ? 0xFF1D415C : POPUP_SELECTED) : (hov ? POPUP_HOVER : 0x00000000);
                if (rowBg != 0) {
                    g.fill(innerX, ry, innerX + rowW, ry + itemHeight - 1, rowBg);
                }
                if (item.selected()) {
                    g.fill(innerX, ry + 2, innerX + 2, ry + itemHeight - 3, ACCENT);
                }

                // Checkmark
                if (item.selected()) {
                    g.text(font, "✓", innerX + 6, ry + (itemHeight - font.lineHeight) / 2 + 1, SUCCESS, false);
                }

                // Optional right badge
                int badgeReserve = 0;
                if (item.badge() != null && !item.badge().isEmpty()) {
                    int bw = font.width(item.badge()) + 8;
                    int bx = innerX + rowW - bw - 4;
                    int by = ry + (itemHeight - 12) / 2;
                    g.fill(bx, by, bx + bw, by + 12, 0xFF1E293B);
                    g.text(font, item.badge(), bx + 4, by + 2, TEXT_SECONDARY, false);
                    badgeReserve = bw + 8;
                }

                int textX = innerX + 18;
                int maxTextW = Math.max(20, rowW - 22 - badgeReserve);
                if (item.subtitle() != null && !item.subtitle().isEmpty()) {
                    g.text(font, truncate(font, item.label(), maxTextW), textX, ry + 4,
                        item.selected() ? TEXT_PRIMARY : (hov ? TEXT_PRIMARY : 0xFFE2E8F0), false);
                    g.text(font, truncate(font, item.subtitle(), maxTextW), textX, ry + 15, TEXT_MUTED, false);
                } else {
                    g.text(font, truncate(font, item.label(), maxTextW), textX,
                        ry + (itemHeight - font.lineHeight) / 2 + 1,
                        item.selected() ? TEXT_PRIMARY : (hov ? TEXT_PRIMARY : 0xFFE2E8F0), false);
                }
            }
            g.disableScissor();

            if (hasScroll) {
                drawScrollbar(g, innerX + innerW - 3, innerY, innerH, contentHeight, scrollY);
            }
        }

        /** Returns true if click was consumed (either selected an item or clicked inside popup). */
        public boolean mouseClicked(MouseButtonEvent event) {
            double mx = event.x();
            double my = event.y();
            if (!hit(mx, my, x, y, width, height)) {
                return false;
            }
            if (!event.isLeftMouse()) {
                return true;
            }
            int innerX = x + 3;
            int innerY = y + 3;
            int innerW = width - 6;
            int innerH = height - 6;
            if (hit(mx, my, innerX, innerY, innerW, innerH)) {
                int idx = (int) ((my - innerY + scrollY) / itemHeight);
                if (idx >= 0 && idx < items.size()) {
                    playClick();
                    onSelect.accept(items.get(idx));
                }
            }
            return true;
        }

        public boolean mouseScrolled(double mx, double my, double scrollDeltaY) {
            if (!hit(mx, my, x, y, width, height)) {
                return false;
            }
            scrollY = Math.clamp(scrollY - (int) Math.round(scrollDeltaY * itemHeight), 0, maxScroll());
            return true;
        }

        public boolean isEscapeKey(KeyEvent event) {
            return event.key() == InputConstants.KEY_ESCAPE;
        }
    }
}
