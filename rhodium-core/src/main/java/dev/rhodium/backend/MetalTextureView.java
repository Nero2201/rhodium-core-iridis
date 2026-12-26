package dev.rhodium.backend;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;

/**
 * View onto a mip range of a {@link MetalTexture}. Avoids allocating a native view handle when
 * referencing the full mip range of the underlying texture.
 */
public final class MetalTextureView implements GpuTextureView {
    private final MetalDevice device;
    private final MetalTexture texture;
    private final int baseMipLevel;
    private final int mipLevels;
    private volatile long ownedViewHandle;
    private boolean closed;

    public MetalTextureView(MetalDevice device, MetalTexture texture, int baseMipLevel, int mipLevels) {
        this.device = device;
        this.texture = texture;
        this.baseMipLevel = baseMipLevel;
        this.mipLevels = mipLevels;
        if (baseMipLevel != 0 || mipLevels != texture.getMipLevels()) {
            this.ownedViewHandle = MetalNative.textureView(
                texture.handle(), MetalConst.FMT_INVALID, baseMipLevel, mipLevels, 0, texture.getDepthOrLayers()
            );
        }
        texture.addView();
    }

    public long handle() {
        long own = ownedViewHandle;
        if (own != 0L) {
            return own;
        }
        return texture.handle();
    }

    public MetalTexture metalTexture() {
        return texture;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public GpuTexture texture() {
        return texture;
    }

    @Override
    public int baseMipLevel() {
        return baseMipLevel;
    }

    @Override
    public int mipLevels() {
        return mipLevels;
    }

    @Override
    public int getWidth(int mipLevel) {
        return texture.getWidth(baseMipLevel + mipLevel);
    }

    @Override
    public int getHeight(int mipLevel) {
        return texture.getHeight(baseMipLevel + mipLevel);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        long h = ownedViewHandle;
        if (h != 0L) {
            device.encoder().deferDestroy(() -> {
                ownedViewHandle = 0L;
                MetalNative.release(h);
            });
        }
        texture.removeView();
    }
}
