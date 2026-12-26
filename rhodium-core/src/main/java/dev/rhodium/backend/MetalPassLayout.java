package dev.rhodium.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import it.unimi.dsi.fastutil.bytes.ByteList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Plans how a Minecraft 26.4 RenderPearl {@link RenderPassLayout} (including multi-subpass OIT
 * transparency passes) maps onto Apple Silicon Metal render passes.
 *
 * <p>When all color attachments fit within Apple Silicon's 64-byte/pixel TBDR tile memory (all
 * vanilla passes), subpasses merge into a single {@code MTLRenderCommandEncoder} and input
 * attachments are read directly from tile memory via framebuffer fetch ({@code [[color(slot)]]}).
 * Larger layouts transparently fall back to split encoders per subpass.
 */
public final class MetalPassLayout {
    static final int TILE_BYTES_PER_PIXEL = 64;
    static final int MAX_COLOR_ATTACHMENTS = 8;

    private static final ConcurrentHashMap<RenderPassLayout, MetalPassLayout> CACHE = new ConcurrentHashMap<>();

    private final int[] colorSlot;
    private final GpuFormat[] slotFormats;
    private final int depthAttachment;
    private final boolean merged;
    private final int subpassCount;

    private MetalPassLayout(RenderPassLayout layout) {
        List<GpuFormat> formats = layout.attachmentFormats();
        this.colorSlot = new int[formats.size()];
        int colors = 0;
        int depth = -1;
        int bytes = 0;
        for (int i = 0; i < formats.size(); i++) {
            GpuFormat fmt = formats.get(i);
            if (fmt.hasColorAspect()) {
                this.colorSlot[i] = colors++;
                bytes += fmt.blockSize();
            } else {
                this.colorSlot[i] = -1;
                depth = i;
            }
        }
        this.slotFormats = new GpuFormat[colors];
        for (int i = 0; i < formats.size(); i++) {
            if (this.colorSlot[i] >= 0) {
                this.slotFormats[this.colorSlot[i]] = formats.get(i);
            }
        }
        this.depthAttachment = depth;
        this.subpassCount = layout.subpasses().size();
        this.merged = this.subpassCount <= 1 || (colors <= MAX_COLOR_ATTACHMENTS && bytes <= TILE_BYTES_PER_PIXEL);
    }

    public static MetalPassLayout of(RenderPassLayout layout) {
        return CACHE.computeIfAbsent(layout, MetalPassLayout::new);
    }

    public boolean isMerged() { return merged; }
    public int subpassCount() { return subpassCount; }
    public int depthAttachment() { return depthAttachment; }
    public int colorSlotCount() { return slotFormats.length; }
    public GpuFormat slotFormat(int slot) { return slotFormats[slot]; }

    public int[] outputSlots(RenderPassLayout.Subpass subpass) {
        ByteList colors = subpass.colorAttachments();
        int[] slots = new int[colors.size()];
        for (int i = 0; i < slots.length; i++) {
            int att = colors.getByte(i);
            slots[i] = att < 0 ? -1 : (merged ? colorSlot[att] : i);
        }
        return slots;
    }

    public int[] inputSlots(RenderPassLayout.Subpass subpass) {
        ByteList inputs = subpass.inputAttachments();
        int[] slots = new int[inputs.size()];
        for (int k = 0; k < slots.length; k++) {
            int att = inputs.getByte(k);
            slots[k] = att < 0 ? -1 : colorSlot[att];
        }
        return slots;
    }

    public int[] encoderColors(RenderPassLayout layout, int subpass) {
        if (merged) {
            int[] attachments = new int[slotFormats.length];
            for (int i = 0; i < colorSlot.length; i++) {
                if (colorSlot[i] >= 0) {
                    attachments[colorSlot[i]] = i;
                }
            }
            return attachments;
        }
        ByteList colors = layout.subpass(subpass).colorAttachments();
        int[] attachments = new int[colors.size()];
        for (int i = 0; i < attachments.length; i++) {
            attachments[i] = colors.getByte(i);
        }
        return attachments;
    }

    public int encoderDepth(RenderPassLayout layout, int subpass) {
        return merged ? depthAttachment : layout.subpass(subpass).depthStencilAttachment();
    }

    public int[][] attachmentUse(RenderPassLayout layout) {
        int n = colorSlot.length;
        int[] first = new int[n];
        int[] last = new int[n];
        Arrays.fill(first, Integer.MAX_VALUE);
        Arrays.fill(last, -1);
        for (RenderPassLayout.Subpass subpass : layout.subpasses()) {
            int s = subpass.index();
            for (ByteList list : List.of(subpass.colorAttachments(), subpass.inputAttachments())) {
                for (int i = 0; i < list.size(); i++) {
                    int a = list.getByte(i);
                    if (a >= 0) {
                        first[a] = Math.min(first[a], s);
                        last[a] = Math.max(last[a], s);
                    }
                }
            }
            int d = subpass.depthStencilAttachment();
            if (d >= 0) {
                first[d] = Math.min(first[d], s);
                last[d] = Math.max(last[d], s);
            }
        }
        return new int[][] { first, last };
    }
}
