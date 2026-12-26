package dev.rhodium.backend;

import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import dev.rhodium.nativebridge.MetalNative;
import java.util.OptionalLong;

/**
 * GPU synchronization fence backed by the monotonic submit index tracked by {@link MetalCommandEncoder}.
 * Correctly honors {@code timeoutNs == 0L} as a non-blocking poll and {@code timeoutNs < 0L}
 * ({@link GpuFence#NO_TIMEOUT}) as a blocking wait.
 */
public final class MetalFence implements GpuFence {
    private static final long MAX_WAIT_NS = 5_000_000_000L;

    private final MetalCommandEncoder encoder;
    private final long context;
    private final long submitIndex;
    private boolean completed;

    public MetalFence(MetalCommandEncoder encoder, long context, long submitIndex) {
        this.encoder = encoder;
        this.context = context;
        this.submitIndex = submitIndex;
    }

    @Override
    public boolean awaitCompletion(long timeoutNs) {
        if (completed) {
            return true;
        }
        if (encoder.completedSubmitIndex() >= submitIndex) {
            completed = true;
            return true;
        }
        if (timeoutNs == 0L) {
            // Non-blocking poll (e.g. StagedVertexBuffer buffer recycling).
            return false;
        }
        if (submitIndex >= encoder.currentSubmitIndex()) {
            // Fence belongs to the not-yet-submitted command buffer; cannot complete before submit().
            return false;
        }
        long waitNs = timeoutNs < 0L ? MAX_WAIT_NS : timeoutNs;
        boolean done = MetalNative.contextWaitSubmit(context, submitIndex, waitNs);
        if (done) {
            completed = true;
        }
        return done;
    }

    @Override
    public void close() {
        completed = true;
    }

    /** Timestamp query pool backed by monotonic nanoseconds. */
    public static final class QueryPool implements GpuQueryPool {
        private final long[] values;
        private final boolean[] valid;

        public QueryPool(int size) {
            this.values = new long[Math.max(1, size)];
            this.valid = new boolean[this.values.length];
        }

        public void record(int index) {
            if (index >= 0 && index < values.length) {
                values[index] = System.nanoTime();
                valid[index] = true;
            }
        }

        @Override
        public int size() {
            return values.length;
        }

        @Override
        public OptionalLong getValue(int index) {
            if (index < 0 || index >= values.length || !valid[index]) {
                return OptionalLong.empty();
            }
            return OptionalLong.of(values[index]);
        }

        @Override
        public OptionalLong[] getValues(int first, int count) {
            OptionalLong[] out = new OptionalLong[count];
            for (int i = 0; i < count; i++) {
                out[i] = getValue(first + i);
            }
            return out;
        }

        @Override
        public void close() {}
    }
}
