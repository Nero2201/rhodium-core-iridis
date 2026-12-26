package dev.rhodium.backend;

import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import java.util.OptionalDouble;

/**
 * Native {@code id<MTLSamplerState>} supporting standard sampling as well as hardware depth
 * comparison sampling for Iris shadow maps.
 */
public final class MetalSampler implements GpuSampler {
    private final MetalDevice device;
    private volatile long handle;
    private final AddressMode addressModeU;
    private final AddressMode addressModeV;
    private final FilterMode minFilter;
    private final FilterMode magFilter;
    private final int maxAnisotropy;
    private final OptionalDouble maxLod;
    private final int compareFunc;
    private boolean closed;

    public MetalSampler(
        MetalDevice device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod
    ) {
        this(device, addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod, MetalConst.COMPARE_NONE);
    }

    public MetalSampler(
        MetalDevice device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod,
        int compareFunc
    ) {
        this(device, addressModeU, addressModeV, minFilter, magFilter, -1, maxAnisotropy, maxLod, compareFunc);
    }

    public MetalSampler(
        MetalDevice device,
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int explicitMipFilter,
        int maxAnisotropy,
        OptionalDouble maxLod,
        int compareFunc
    ) {
        this.device = device;
        this.addressModeU = addressModeU;
        this.addressModeV = addressModeV;
        this.minFilter = minFilter;
        this.magFilter = magFilter;
        this.maxAnisotropy = Math.max(1, Math.min(16, maxAnisotropy));
        this.maxLod = maxLod;
        this.compareFunc = compareFunc;

        float lodMax = maxLod.isPresent() ? (float) maxLod.getAsDouble() : Float.MAX_VALUE;
        int mipFilter;
        if (explicitMipFilter >= 0) {
            mipFilter = explicitMipFilter;
        } else {
            mipFilter = (maxLod.isPresent() && maxLod.getAsDouble() <= 0.0)
                ? MetalConst.MIP_NONE
                : (minFilter == FilterMode.LINEAR ? MetalConst.MIP_LINEAR : MetalConst.MIP_NEAREST);
        }

        this.handle = MetalNative.samplerCreate(
            device.context(),
            MetalFormatMapper.toAddressMode(addressModeU),
            MetalFormatMapper.toAddressMode(addressModeV),
            MetalFormatMapper.toAddressMode(addressModeU),
            MetalFormatMapper.toFilterMode(minFilter),
            MetalFormatMapper.toFilterMode(magFilter),
            mipFilter,
            lodMax,
            this.maxAnisotropy,
            compareFunc
        );
        if (this.handle == 0L) {
            throw new IllegalStateException("Failed to create MTLSamplerState");
        }
    }

    public long handle() {
        long h = handle;
        if (h == 0L) {
            throw new IllegalStateException("Attempted to use destroyed MetalSampler");
        }
        return h;
    }

    public int compareFunc() {
        return compareFunc;
    }

    @Override
    public AddressMode getAddressModeU() {
        return addressModeU;
    }

    @Override
    public AddressMode getAddressModeV() {
        return addressModeV;
    }

    @Override
    public FilterMode getMinFilter() {
        return minFilter;
    }

    @Override
    public FilterMode getMagFilter() {
        return magFilter;
    }

    @Override
    public int getMaxAnisotropy() {
        return maxAnisotropy;
    }

    @Override
    public OptionalDouble getMaxLod() {
        return maxLod;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        long h = handle;
        if (h != 0L) {
            device.encoder().deferDestroy(() -> {
                handle = 0L;
                MetalNative.release(h);
            });
        }
    }
}
