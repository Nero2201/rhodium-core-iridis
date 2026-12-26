package dev.rhodium.backend;

import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import java.nio.ByteBuffer;

/**
 * Compiled native {@code id<MTLComputePipelineState>} for Iris/OptiFine compute stages ({@code *.csh}).
 */
public final class MetalComputePipeline implements AutoCloseable {
    private final MetalDevice device;
    private final String label;
    private long psoHandle;
    private final int localSizeX;
    private final int localSizeY;
    private final int localSizeZ;
    private boolean closed;

    private MetalComputePipeline(MetalDevice device, String label, long psoHandle, int lx, int ly, int lz) {
        this.device = device;
        this.label = label;
        this.psoHandle = psoHandle;
        this.localSizeX = Math.max(1, lx);
        this.localSizeY = Math.max(1, ly);
        this.localSizeZ = Math.max(1, lz);
    }

    public static MetalComputePipeline compileSpirv(
        MetalDevice device,
        String label,
        ByteBuffer spirv,
        String entryPoint,
        int bindingCount,
        int localSizeX,
        int localSizeY,
        int localSizeZ
    ) {
        MetalShaderCompiler.Result msl = MetalShaderCompiler.translate(
            spirv,
            MetalShaderCompiler.Options.forShaderPack(MetalShaderCompiler.EXEC_COMPUTE, entryPoint, bindingCount, false)
        );
        return compileMsl(device, label, msl.mslSource(), msl.entryPoint(), MetalConst.MATH_RELAXED, localSizeX, localSizeY, localSizeZ);
    }

    public static MetalComputePipeline compileMsl(
        MetalDevice device,
        String label,
        String mslSource,
        String entryPoint,
        int mathMode,
        int localSizeX,
        int localSizeY,
        int localSizeZ
    ) {
        long lib = MetalNative.libraryCreate(device.context(), mslSource, mathMode);
        try {
            long pso = MetalNative.computePipelineCreate(device.context(), lib, entryPoint, label);
            return new MetalComputePipeline(device, label, pso, localSizeX, localSizeY, localSizeZ);
        } finally {
            MetalNative.release(lib);
        }
    }

    public String label() { return label; }
    public long handle() { return psoHandle; }
    public int localSizeX() { return localSizeX; }
    public int localSizeY() { return localSizeY; }
    public int localSizeZ() { return localSizeZ; }
    public boolean isClosed() { return closed; }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        long h = psoHandle;
        psoHandle = 0L;
        if (h != 0L) {
            device.encoder().deferDestroy(() -> MetalNative.release(h));
        }
    }
}
