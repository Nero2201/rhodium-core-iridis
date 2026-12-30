package dev.rhodium.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.rhodium.nativebridge.MetalNative;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryUtil;

/**
 * Apple Silicon unified-memory {@link GpuBuffer} backed directly by an {@code id<MTLBuffer>}.
 * Mapping returns a direct {@link ByteBuffer} view over {@code [MTLBuffer contents]} with zero copy.
 */
public final class MetalBuffer implements GpuBuffer {
    private record PendingCopy(long submitIndex, MetalBuffer src, long srcOffset, long dstOffset, long length) {}

    private final MetalDevice device;
    private volatile long handle;
    private final long contentsAddress;
    private final long gpuAddress;
    private final int usage;
    private final long size;
    private boolean closed;
    private List<PendingCopy> pendingCopies;

    public MetalBuffer(MetalDevice device, long handle, int usage, long size) {
        this.device = device;
        this.handle = handle;
        this.contentsAddress = MetalNative.bufferContents(handle);
        this.gpuAddress = MetalNative.bufferGpuAddress(handle);
        this.usage = usage;
        this.size = size;
    }

    public long handle() {
        long h = handle;
        if (h == 0L) {
            throw new IllegalStateException("Attempted to use a destroyed MetalBuffer");
        }
        return h;
    }

    public long contentsAddress() {
        return contentsAddress;
    }

    public long gpuAddress() {
        return gpuAddress;
    }

    /** Records an unsubmitted GPU {@code copyToBuffer} so CPU UMA readers see fresh staged bytes before submit. */
    void recordPendingCopy(long submitIndex, MetalBuffer src, long srcOffset, long dstOffset, long length) {
        if (src == null || src.contentsAddress == 0L || length <= 0L) return;
        if (pendingCopies == null) {
            pendingCopies = new ArrayList<>(2);
        } else if (!pendingCopies.isEmpty() && pendingCopies.getFirst().submitIndex != submitIndex) {
            pendingCopies.clear();
        }
        if (pendingCopies.size() >= 16) {
            pendingCopies.removeFirst();
        }
        pendingCopies.add(new PendingCopy(submitIndex, src, srcOffset, dstOffset, length));
    }

    /**
     * Returns a CPU-readable UMA address for {@code [dstOffset, dstOffset + neededBytes)}, transparently
     * resolving any unsubmitted {@code copyToBuffer} staging source recorded in {@code currentSubmit}.
     */
    public long resolveReadableAddress(long currentSubmit, long dstOffset, long neededBytes) {
        if (pendingCopies != null) {
            for (int i = pendingCopies.size() - 1; i >= 0; i--) {
                PendingCopy p = pendingCopies.get(i);
                if (p.submitIndex != currentSubmit) continue;
                if (dstOffset >= p.dstOffset && dstOffset + neededBytes <= p.dstOffset + p.length
                    && !p.src.isClosed() && p.src.contentsAddress != 0L) {
                    return p.src.contentsAddress + p.srcOffset + (dstOffset - p.dstOffset);
                }
            }
        }
        return contentsAddress != 0L ? contentsAddress + dstOffset : 0L;
    }

    /** Returns the readable byte span starting at {@code dstOffset}, matching {@link #resolveReadableAddress}. */
    public long resolveReadableSpan(long currentSubmit, long dstOffset, long minBytes) {
        if (pendingCopies != null) {
            for (int i = pendingCopies.size() - 1; i >= 0; i--) {
                PendingCopy p = pendingCopies.get(i);
                if (p.submitIndex != currentSubmit) continue;
                if (dstOffset >= p.dstOffset && dstOffset + minBytes <= p.dstOffset + p.length
                    && !p.src.isClosed() && p.src.contentsAddress != 0L) {
                    return (p.dstOffset + p.length) - dstOffset;
                }
            }
        }
        return Math.max(0L, size - dstOffset);
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public int usage() {
        return usage;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        if (closed) {
            throw new IllegalStateException("Cannot map closed MetalBuffer");
        }
        if (contentsAddress == 0L) {
            throw new IllegalStateException("Cannot map GPU-private MetalBuffer");
        }
        if (offset < 0 || length < 0 || offset + length > size) {
            throw new IndexOutOfBoundsException("Map range [" + offset + ", " + (offset + length) + ") exceeds buffer size " + size);
        }
        if (read) {
            device.encoder().waitForGpuIdle();
        }
        ByteBuffer view = MemoryUtil.memByteBuffer(contentsAddress + offset, (int) length);
        return new GpuBufferSlice.MappedView(new GpuBufferSlice(this, offset, length), view, () -> {});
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
