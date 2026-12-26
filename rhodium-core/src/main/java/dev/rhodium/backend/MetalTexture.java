package dev.rhodium.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;

/**
 * Native {@code id<MTLTexture>} implementing RenderPearl's {@link GpuTexture} plus extended
 * metadata (native format, texture type, storage capability) for shaderpacks and MetalFX.
 */
public final class MetalTexture implements GpuTexture {
    private final MetalDevice device;
    private volatile long handle;
    private final int usage;
    private final String label;
    private final GpuFormat format;
    private final int metalFormat;
    private final int width;
    private final int height;
    private final int depthOrLayers;
    private final int mipLevels;
    private final int textureType;
    private int openViews;
    private boolean closed;
    private boolean destroyQueued;

    public MetalTexture(
        MetalDevice device,
        int usage,
        String label,
        GpuFormat format,
        int metalFormat,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels,
        int textureType,
        int nativeUsage
    ) {
        this.device = device;
        this.usage = usage;
        this.label = label != null ? label : "";
        this.format = format;
        this.metalFormat = metalFormat;
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.depthOrLayers = Math.max(1, depthOrLayers);
        this.mipLevels = Math.max(1, mipLevels);
        this.textureType = textureType;
        this.handle = MetalNative.textureCreate(
            device.context(), metalFormat, this.width, this.height, this.depthOrLayers, this.mipLevels, textureType, nativeUsage
        );
        if (this.handle == 0L) {
            throw new IllegalStateException("Failed to create MetalTexture " + this.label + " (" + this.width + "x" + this.height + ")");
        }
        if (device.isDebuggingEnabled() && !this.label.isEmpty()) {
            MetalNative.setLabel(this.handle, this.label);
        }
    }

    public static int toNativeUsage(int rpUsage, boolean storage) {
        int u = MetalConst.TEX_USAGE_SAMPLE;
        if ((rpUsage & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0) {
            u |= MetalConst.TEX_USAGE_RENDER_TARGET;
        }
        if ((rpUsage & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
            u |= MetalConst.TEX_USAGE_SAMPLE;
        }
        if (storage) {
            u |= MetalConst.TEX_USAGE_STORAGE;
        }
        return u;
    }

    public long handle() {
        long h = handle;
        if (h == 0L) {
            throw new IllegalStateException("Attempted to use destroyed MetalTexture " + label);
        }
        return h;
    }

    synchronized void addView() {
        if (destroyQueued) {
            throw new IllegalStateException("Cannot create view for already-destroyed MetalTexture " + label);
        }
        openViews++;
    }

    synchronized void removeView() {
        openViews--;
        if (openViews < 0) {
            openViews = 0;
        }
        if (closed && openViews == 0) {
            queueDestroy();
        }
    }

    private void queueDestroy() {
        if (destroyQueued) return;
        destroyQueued = true;
        long h = handle;
        if (h != 0L) {
            device.encoder().deferDestroy(() -> {
                handle = 0L;
                MetalNative.release(h);
            });
        }
    }

    public int metalFormat() {
        return metalFormat;
    }

    public int textureType() {
        return textureType;
    }

    @Override
    public int getWidth(int mipLevel) {
        return Math.max(1, width >> mipLevel);
    }

    @Override
    public int getHeight(int mipLevel) {
        return Math.max(1, height >> mipLevel);
    }

    @Override
    public int getDepthOrLayers() {
        return depthOrLayers;
    }

    @Override
    public int getMipLevels() {
        return mipLevels;
    }

    @Override
    public GpuFormat getFormat() {
        return format;
    }

    @Override
    public int usage() {
        return usage;
    }

    @Override
    public String getLabel() {
        return label;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (openViews == 0) {
            queueDestroy();
        }
    }
}
