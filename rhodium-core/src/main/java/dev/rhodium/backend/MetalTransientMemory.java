package dev.rhodium.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import dev.rhodium.nativebridge.MetalNative;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryUtil;

/**
 * Zero-copy unified-memory transient allocator for Apple Silicon.
 * Because Apple GPUs share physical memory with the CPU ({@code MTLResourceStorageModeShared}),
 * staging and GPU transient allocations both allocate linearly from recycled shared slabs that
 * return to the free pool once their {@code submitIndex} has completed on the GPU.
 */
public final class MetalTransientMemory implements TransientMemory {
    private static final long DEFAULT_SLAB_SIZE = 4L * 1024L * 1024L; // 4 MiB per slab
    private static final int ALL_USAGES =
        GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST
            | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_INDIRECT_PARAMETERS;

    private final MetalDevice device;
    private final MetalCommandEncoder encoder;
    private final ArrayDeque<Slab> freeSlabs = new ArrayDeque<>();
    private final ArrayDeque<InFlightSlab> retiredSlabs = new ArrayDeque<>();
    private final List<ByteBuffer> cpuScratch = new ArrayList<>();
    private Slab currentSlab;

    private record InFlightSlab(long submitIndex, Slab slab) {}

    private static final class Slab {
        final MetalBuffer buffer;
        long cursor;

        Slab(MetalBuffer buffer) {
            this.buffer = buffer;
            this.cursor = 0L;
        }
    }

    public MetalTransientMemory(MetalDevice device, MetalCommandEncoder encoder) {
        this.device = device;
        this.encoder = encoder;
    }

    /** Called at the end of every command buffer submit to recycle completed slabs. */
    public void onSubmit(long submittedIndex, long completedIndex) {
        if (currentSlab != null && currentSlab.cursor > 0L) {
            retiredSlabs.addLast(new InFlightSlab(submittedIndex, currentSlab));
            currentSlab = null;
        }
        while (!retiredSlabs.isEmpty() && retiredSlabs.peekFirst().submitIndex <= completedIndex) {
            Slab s = retiredSlabs.removeFirst().slab;
            s.cursor = 0L;
            if (freeSlabs.size() < 8 && s.buffer.size() <= DEFAULT_SLAB_SIZE * 2) {
                freeSlabs.addLast(s);
            } else {
                s.buffer.close();
            }
        }
        for (ByteBuffer buf : cpuScratch) {
            MemoryUtil.memFree(buf);
        }
        cpuScratch.clear();
    }

    public void destroy() {
        if (currentSlab != null) {
            currentSlab.buffer.close();
            currentSlab = null;
        }
        while (!freeSlabs.isEmpty()) {
            freeSlabs.removeFirst().buffer.close();
        }
        while (!retiredSlabs.isEmpty()) {
            retiredSlabs.removeFirst().slab.buffer.close();
        }
        for (ByteBuffer buf : cpuScratch) {
            MemoryUtil.memFree(buf);
        }
        cpuScratch.clear();
    }

    private GpuBufferSlice allocateSlice(long size, long alignment) {
        long align = Math.max(16L, alignment);
        long allocSize = alignUp(Math.max(16L, size), 16L);

        if (currentSlab == null || alignUp(currentSlab.cursor, align) + allocSize > currentSlab.buffer.size()) {
            if (currentSlab != null) {
                retiredSlabs.addLast(new InFlightSlab(encoder.currentSubmitIndex(), currentSlab));
                currentSlab = null;
            }
            currentSlab = acquireSlab(allocSize);
        }

        long offset = alignUp(currentSlab.cursor, align);
        currentSlab.cursor = offset + allocSize;
        return new GpuBufferSlice(currentSlab.buffer, offset, allocSize);
    }

    private Slab acquireSlab(long minSize) {
        long completed = encoder.completedSubmitIndex();
        while (!retiredSlabs.isEmpty() && retiredSlabs.peekFirst().submitIndex <= completed) {
            Slab s = retiredSlabs.removeFirst().slab;
            s.cursor = 0L;
            freeSlabs.addLast(s);
        }
        for (var it = freeSlabs.iterator(); it.hasNext(); ) {
            Slab s = it.next();
            if (s.buffer.size() >= minSize) {
                it.remove();
                s.cursor = 0L;
                return s;
            }
        }
        long slabSize = Math.max(DEFAULT_SLAB_SIZE, alignUp(minSize, 65536L));
        long handle = MetalNative.bufferCreate(device.context(), slabSize, false);
        if (handle == 0L) {
            throw new IllegalStateException("Failed to allocate transient Metal slab of " + slabSize + " bytes");
        }
        return new Slab(new MetalBuffer(device, handle, ALL_USAGES, slabSize));
    }

    private static long alignUp(long value, long alignment) {
        long rem = value % alignment;
        return rem == 0L ? value : value + (alignment - rem);
    }

    @Override
    public ByteBuffer allocateCpu(long size, long alignment, long paddingBefore, long paddingAfter) {
        long total = Math.max(16L, paddingBefore + size + paddingAfter);
        ByteBuffer buf = MemoryUtil.memAlloc((int) total);
        cpuScratch.add(buf);
        buf.position((int) paddingBefore);
        buf.limit((int) (paddingBefore + size));
        return buf.slice();
    }

    @Override
    public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, int usage, long paddingBefore, long paddingAfter) {
        return allocateGpuMapped(size, alignment, usage, paddingBefore, paddingAfter);
    }

    @Override
    public GpuBufferSlice allocateGpu(long size, long alignment, int usage, long paddingBefore, long paddingAfter) {
        GpuBufferSlice full = allocateSlice(paddingBefore + size + paddingAfter, alignment);
        return new GpuBufferSlice(full.buffer(), full.offset() + paddingBefore, size);
    }

    @Override
    public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, int usage, long paddingBefore, long paddingAfter) {
        GpuBufferSlice slice = allocateGpu(size, alignment, usage, paddingBefore, paddingAfter);
        MetalBuffer mb = (MetalBuffer) slice.buffer();
        ByteBuffer view = MemoryUtil.memByteBuffer(mb.contentsAddress() + slice.offset(), (int) slice.length());
        return new GpuBufferSlice.MappedView(slice, view, () -> {});
    }

    @Override
    public GpuBufferSlice uploadStaging(List<ByteBuffer> buffers, long alignment, int usage, long paddingBefore, long paddingAfter) {
        return uploadGpu(buffers, alignment, usage, paddingBefore, paddingAfter);
    }

    @Override
    public GpuBufferSlice uploadGpu(List<ByteBuffer> buffers, long alignment, int usage, long paddingBefore, long paddingAfter) {
        long total = 0L;
        for (ByteBuffer b : buffers) {
            total += b.remaining();
        }
        GpuBufferSlice slice = allocateGpu(total, alignment, usage, paddingBefore, paddingAfter);
        MetalBuffer mb = (MetalBuffer) slice.buffer();
        long dst = mb.contentsAddress() + slice.offset();
        for (ByteBuffer b : buffers) {
            int rem = b.remaining();
            if (rem > 0) {
                if (b.isDirect()) {
                    MemoryUtil.memCopy(MemoryUtil.memAddress(b), dst, rem);
                } else {
                    ByteBuffer view = MemoryUtil.memByteBuffer(dst, rem);
                    view.put(b.duplicate());
                }
                dst += rem;
            }
        }
        return slice;
    }

    @Override
    public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> buffers, long alignment, int usage) {
        return multiUploadGpu(buffers, alignment, usage);
    }

    @Override
    public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> buffers, long alignment, int usage) {
        List<GpuBufferSlice> out = new ArrayList<>(buffers.size());
        for (ByteBuffer b : buffers) {
            out.add(uploadGpu(List.of(b), alignment, usage, 0L, 0L));
        }
        return out;
    }
}
