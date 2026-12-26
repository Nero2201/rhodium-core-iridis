package dev.rhodium.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.function.Supplier;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * Active native {@code id<MTLRenderCommandEncoder>} implementing RenderPearl's {@link RenderPassBackend}.
 *
 * <p>Handles Minecraft 26.4 conventions cleanly:
 * <ul>
 *   <li>Clockwise front-facing winding ({@code front_ccw = false}) compensating for SPIRV-Cross
 *       {@code FLIP_VERTEX_Y} so backface culling matches OpenGL/Vulkan exactly.</li>
 *   <li>Zero-cost Apple Silicon TBDR merged subpasses with tile-memory input attachments, plus
 *       automatic split-encoder fallback when a layout exceeds tile capacity.</li>
 *   <li>Triangle-fan expansion for sky draws, partial {@code RenderArea} scissor clipping, and
 *       uniform reset across pipeline switches.</li>
 * </ul>
 */
public final class MetalRenderPass implements RenderPassBackend {
    private static final int ALL_RASTER_STAGES = MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT;
    private static final int MAX_UNIFORM_SLOTS = MetalConst.MAX_TEXTURES;

    private final MetalDevice device;
    private final MetalCommandEncoder encoder;
    private final RenderPassDescriptor descriptor;
    private final MetalPassLayout plan;
    private long encHandle;
    private final int width;
    private final int height;
    private final RenderPass.RenderArea renderArea;
    private boolean hasDepth;
    private int subpassIndex;

    private MetalRenderPipeline activePipeline;
    private int activePrimitive = MetalConst.PRIM_TRIANGLE;
    private boolean isTriangleFan;

    private final Object[] pendingUniforms = new Object[MAX_UNIFORM_SLOTS];
    private final boolean[] dirtyUniforms = new boolean[MAX_UNIFORM_SLOTS];
    private int maxDirtyUniform = -1;
    private int maxBoundUniform = -1;

    private final long[] boundVertexBuffers = new long[MetalConst.MAX_VERTEX_BUFFERS];
    private final MetalBuffer[] boundVertexBufferObjs = new MetalBuffer[MetalConst.MAX_VERTEX_BUFFERS];
    private final long[] boundVertexOffsets = new long[MetalConst.MAX_VERTEX_BUFFERS];
    private boolean hasViewport;
    private int vpX, vpY, vpW, vpH;
    private int scissorX, scissorY, scissorW, scissorH;

    private MetalBuffer indexBuffer;
    private int indexType = MetalConst.INDEX_UINT16;
    private int indexBytes = 2;

    private int debugDepth;
    private boolean ended;

    public MetalRenderPass(
        MetalDevice device,
        MetalCommandEncoder encoder,
        RenderPassDescriptor descriptor,
        MetalPassLayout plan,
        long encHandle,
        int width,
        int height,
        boolean hasDepth
    ) {
        this.device = device;
        this.encoder = encoder;
        this.descriptor = descriptor;
        this.plan = plan;
        this.encHandle = encHandle;
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.renderArea = descriptor != null ? descriptor.renderArea() : null;
        this.hasDepth = hasDepth;
        disableScissor();
    }

    public long encoderHandle() { return encHandle; }
    public MetalCommandEncoder encoder() { return encoder; }
    public RenderPassDescriptor descriptor() { return descriptor; }
    public int width() { return width; }
    public int height() { return height; }
    public MetalRenderPipeline activePipeline() { return activePipeline; }
    public MetalBuffer indexBuffer() { return indexBuffer; }
    public int indexType() { return indexType; }
    public int indexBytes() { return indexBytes; }

    public MetalBuffer boundVertexBuffer(int slot) {
        return (slot >= 0 && slot < boundVertexBufferObjs.length) ? boundVertexBufferObjs[slot] : null;
    }

    public long boundVertexOffset(int slot) {
        return (slot >= 0 && slot < boundVertexOffsets.length) ? boundVertexOffsets[slot] : 0L;
    }

    public Object boundUniform(String name) {
        if (activePipeline == null) return null;
        int idx = activePipeline.findUniformIndex(name);
        return (idx >= 0 && idx < pendingUniforms.length) ? pendingUniforms[idx] : null;
    }

    public long primaryColorTextureHandle() {
        if (descriptor == null || descriptor.attachments().isEmpty()) return 0L;
        for (var att : descriptor.attachments()) {
            var tv = att.textureView();
            if (tv != null && tv.texture().getFormat().hasColorAspect() && tv.texture() instanceof MetalTexture mt) {
                return mt.handle();
            }
        }
        return 0L;
    }

    public void end() {
        if (ended) return;
        ended = true;
        if (device.isDebuggingEnabled()) {
            while (debugDepth > 0) {
                MetalNative.passPopDebug(encHandle);
                debugDepth--;
            }
        }
        MetalNative.passEnd(encHandle);
        encHandle = 0L;
    }

    @Override
    public void nextSubpass() {
        subpassIndex++;
        if (plan != null && plan.isMerged()) {
            // Merged TBDR tile pass: all attachments live in tile memory on the same encoder!
            return;
        }
        if (descriptor != null && plan != null && subpassIndex < plan.subpassCount()) {
            MetalNative.passEnd(encHandle);
            this.hasDepth = plan.encoderDepth(descriptor.layout(), subpassIndex) >= 0;
            this.encHandle = encoder.beginSubpassEncoder(descriptor, plan, subpassIndex, width, height);
            restoreEncoderState();
        }
    }

    private void restoreEncoderState() {
        MetalNative.passSetScissor(encHandle, scissorX, scissorY, scissorW, scissorH);
        if (hasViewport) {
            MetalNative.passSetViewport(encHandle, vpX, vpY, vpW, vpH, 0.0, 1.0);
        }
        for (int slot = 0; slot < boundVertexBuffers.length; slot++) {
            if (boundVertexBuffers[slot] != 0L) {
                MetalNative.passSetVertexBuffer(encHandle, MetalConst.VERTEX_BUFFER_BASE + slot, boundVertexBuffers[slot], boundVertexOffsets[slot]);
            }
        }
        activePipeline = null;
        if (maxBoundUniform >= 0) {
            int clearLen = Math.min(maxBoundUniform + 1, MAX_UNIFORM_SLOTS);
            Arrays.fill(pendingUniforms, 0, clearLen, null);
            Arrays.fill(dirtyUniforms, 0, clearLen, false);
            maxBoundUniform = -1;
        }
        maxDirtyUniform = -1;
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        if (device.isDebuggingEnabled() && label != null) {
            MetalNative.passPushDebug(encHandle, label.get());
            debugDepth++;
        }
    }

    @Override
    public void popDebugGroup() {
        if (device.isDebuggingEnabled() && debugDepth > 0) {
            MetalNative.passPopDebug(encHandle);
            debugDepth--;
        }
    }

    @Override
    public void setPipeline(BackendRenderPipeline pipeline) {
        MetalRenderPipeline mp = (MetalRenderPipeline) pipeline;
        if (mp == activePipeline) {
            return;
        }
        this.activePipeline = mp;
        this.activePrimitive = mp.primitiveType();
        this.isTriangleFan = mp.isTriangleFan();
        // SPIRV-Cross FLIP_VERTEX_Y negates clip Y, turning OpenGL CCW front faces into Metal CW front faces.
        long dsHandle = hasDepth
            ? mp.depthStateHandle()
            : device.depthState(MetalConst.COMPARE_ALWAYS, false);
        MetalNative.passSetPipeline(
            encHandle,
            mp.psoHandle(hasDepth),
            dsHandle,
            mp.cullMode(),
            false, // MTLWindingClockwise
            mp.wireframe(),
            mp.depthBiasConstant(),
            mp.depthBiasSlope(),
            false
        );
        // Clear pending uniform cache across pipeline switches so stale bindings never leak.
        if (maxBoundUniform >= 0) {
            int clearLen = Math.min(maxBoundUniform + 1, MAX_UNIFORM_SLOTS);
            Arrays.fill(pendingUniforms, 0, clearLen, null);
            Arrays.fill(dirtyUniforms, 0, clearLen, false);
            maxBoundUniform = -1;
        }
        maxDirtyUniform = -1;
    }

    @Override
    public void setUniform(int index, Object value) {
        if (index < 0 || index >= MAX_UNIFORM_SLOTS) {
            return;
        }
        pendingUniforms[index] = value;
        dirtyUniforms[index] = true;
        if (index > maxDirtyUniform) {
            maxDirtyUniform = index;
        }
        if (index > maxBoundUniform) {
            maxBoundUniform = index;
        }
    }

    private void flushUniforms() {
        if (maxDirtyUniform < 0 || activePipeline == null) {
            return;
        }
        int limit = Math.min(maxDirtyUniform + 1, MAX_UNIFORM_SLOTS);
        for (int i = 0; i < limit; i++) {
            if (!dirtyUniforms[i]) continue;
            dirtyUniforms[i] = false;
            if (activePipeline.isTileInput(i)) {
                // Input attachments in merged passes are read directly from Apple Silicon tile memory via [[color(n)]].
                continue;
            }
            Object val = pendingUniforms[i];
            if (val == null) continue;

            int binding = activePipeline.uniformBinding(i);
            UniformType uType = activePipeline.uniformType(i);

            if (val instanceof GpuBufferSlice slice) {
                MetalBuffer mb = (MetalBuffer) slice.buffer();
                if (uType == UniformType.TEXEL_BUFFER) {
                    var u = activePipeline.uniform(i);
                    int fmt = u != null ? MetalFormatMapper.toPixelFormat(u.gpuFormat()) : MetalConst.FMT_RGBA32_FLOAT;
                    long texView = device.acquireTexelBufferView(mb, slice.offset(), slice.length(), fmt);
                    MetalNative.passBindTexture(encHandle, ALL_RASTER_STAGES, binding, texView);
                } else {
                    int bufSlot = Math.min(binding, MetalConst.MAX_UNIFORM_BUFFERS - 1);
                    MetalNative.passBindBuffer(encHandle, ALL_RASTER_STAGES, bufSlot, mb.handle(), slice.offset());
                }
            } else if (val instanceof GpuBuffer buf) {
                MetalBuffer mb = (MetalBuffer) buf;
                int bufSlot = Math.min(binding, MetalConst.MAX_UNIFORM_BUFFERS - 1);
                MetalNative.passBindBuffer(encHandle, ALL_RASTER_STAGES, bufSlot, mb.handle(), 0L);
            } else if (val instanceof TextureViewAndSampler tvs) {
                MetalTextureView tv = (MetalTextureView) tvs.view();
                MetalSampler smp = (MetalSampler) tvs.sampler();
                MetalNative.passBindTexture(encHandle, ALL_RASTER_STAGES, binding, tv.handle());
                if (smp != null && binding < MetalConst.MAX_SAMPLERS) {
                    MetalNative.passBindSampler(encHandle, ALL_RASTER_STAGES, binding, smp.handle());
                }
            } else if (val instanceof MetalTextureView tv) {
                MetalNative.passBindTexture(encHandle, ALL_RASTER_STAGES, binding, tv.handle());
            }
        }
        maxDirtyUniform = -1;
    }

    @Override
    public void pushConstants(ByteBuffer data) {
        if (data == null || !data.hasRemaining()) return;
        int len = data.remaining();
        if (data.isDirect()) {
            MemorySegment seg = MemorySegment.ofAddress(MemoryUtil.memAddress(data)).reinterpret(len);
            MetalNative.passSetBytes(encHandle, ALL_RASTER_STAGES, MetalConst.PUSH_CONSTANT_BUFFER, seg, len);
        } else {
            byte[] arr = new byte[len];
            data.duplicate().get(arr);
            MetalNative.passSetBytes(encHandle, ALL_RASTER_STAGES, MetalConst.PUSH_CONSTANT_BUFFER, MemorySegment.ofArray(arr), len);
        }
    }

    @Override
    public void setViewport(int x, int y, int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (hasViewport && vpX == x && vpY == y && vpW == w && vpH == h) return;
        hasViewport = true;
        vpX = x;
        vpY = y;
        vpW = w;
        vpH = h;
        MetalNative.passSetViewport(encHandle, x, y, w, h, 0.0, 1.0);
    }

    @Override
    public void enableScissor(int x, int y, int w, int h) {
        int x0 = Math.max(0, Math.min(x, width - 1));
        int y0 = Math.max(0, Math.min(y, height - 1));
        int cw = Math.max(1, Math.min(w, width - x0));
        int ch = Math.max(1, Math.min(h, height - y0));
        scissorX = x0;
        scissorY = y0;
        scissorW = cw;
        scissorH = ch;
        MetalNative.passSetScissor(encHandle, x0, y0, cw, ch);
    }

    @Override
    public void disableScissor() {
        if (renderArea != null) {
            enableScissor(renderArea.x(), renderArea.y(), renderArea.width(), renderArea.height());
        } else {
            enableScissor(0, 0, width, height);
        }
    }

    @Override
    public void setVertexBuffer(int slot, GpuBufferSlice slice) {
        if (slice == null) return;
        MetalBuffer mb = (MetalBuffer) slice.buffer();
        long h = mb.handle();
        if (slot >= 0 && slot < boundVertexBuffers.length) {
            if (boundVertexBuffers[slot] == h && boundVertexOffsets[slot] == slice.offset()) {
                return;
            }
            boundVertexBuffers[slot] = h;
            boundVertexBufferObjs[slot] = mb;
            boundVertexOffsets[slot] = slice.offset();
        }
        MetalNative.passSetVertexBuffer(encHandle, MetalConst.VERTEX_BUFFER_BASE + slot, h, slice.offset());
    }

    @Override
    public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
        this.indexBuffer = (MetalBuffer) buffer;
        this.indexType = MetalFormatMapper.toIndexType(type);
        this.indexBytes = type == IndexType.INT ? 4 : 2;
    }

    @Override
    public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        MetalDevice.DrawInterceptor interceptor = device.drawInterceptor();
        if (interceptor != null && activePipeline != null
            && interceptor.onDraw(this, false, vertexCount, instanceCount, firstVertex, 0, firstInstance)) {
            return;
        }
        flushUniforms();
        if (isTriangleFan) {
            drawTriangleFan(null, 0L, vertexCount, instanceCount, firstVertex, firstInstance);
            return;
        }
        MetalNative.passDraw(encHandle, activePrimitive, firstVertex, vertexCount, instanceCount, firstInstance);
    }

    @Override
    public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
        MetalDevice.DrawInterceptor interceptor = device.drawInterceptor();
        if (interceptor != null && activePipeline != null
            && interceptor.onDraw(this, true, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance)) {
            return;
        }
        flushUniforms();
        if (indexBuffer == null) {
            throw new IllegalStateException("Indexed draw called without an active index buffer");
        }
        long byteOffset = (long) firstIndex * indexBytes;
        if (isTriangleFan) {
            drawTriangleFan(indexBuffer, byteOffset, indexCount, instanceCount, vertexOffset, firstInstance);
            return;
        }
        MetalNative.passDrawIndexed(
            encHandle, activePrimitive, indexCount, indexType, indexBuffer.handle(), byteOffset,
            instanceCount, vertexOffset, firstInstance
        );
    }

    @Override
    public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        MetalDevice.DrawInterceptor interceptor = device.drawInterceptor();
        if (interceptor != null && activePipeline != null && indexBuffer != null && drawCount > 0) {
            int base = drawParameters.position();
            boolean allConsumed = true;
            for (int i = 0; i < drawCount; i++) {
                int firstIndex = drawParameters.get(base + i * 3);
                int indexCount = drawParameters.get(base + i * 3 + 1);
                int baseVertex = drawParameters.get(base + i * 3 + 2);
                if (indexCount > 0 && !interceptor.onDraw(this, true, indexCount, instanceCount, firstIndex, baseVertex, firstInstance)) {
                    allConsumed = false;
                }
            }
            if (allConsumed) return;
        }
        flushUniforms();
        if (indexBuffer == null || drawCount <= 0) return;
        if (drawParameters.isDirect() && drawCount > 1) {
            long paramsAddr = MemoryUtil.memAddress(drawParameters);
            MetalNative.passMultiDrawIndexed(
                encHandle, activePrimitive, indexType, indexBuffer.handle(),
                paramsAddr, drawCount, instanceCount, firstInstance
            );
            return;
        }
        int base = drawParameters.position();
        // Matches VkMultiDrawIndexedInfoEXT: (firstIndex, indexCount, vertexOffset)
        for (int i = 0; i < drawCount; i++) {
            int firstIndex = drawParameters.get(base + i * 3);
            int indexCount = drawParameters.get(base + i * 3 + 1);
            int baseVertex = drawParameters.get(base + i * 3 + 2);
            if (indexCount > 0) {
                MetalNative.passDrawIndexed(
                    encHandle, activePrimitive, indexCount, indexType, indexBuffer.handle(),
                    (long) firstIndex * indexBytes, instanceCount, baseVertex, firstInstance
                );
            }
        }
    }

    @Override
    public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts, IntBuffer vertexOffsets, int drawCount) {
        throw new UnsupportedOperationException("multiDrawDirectSeparate is not enabled on Metal backend");
    }

    @Override
    public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
        flushUniforms();
        if (indexBuffer == null || drawCount <= 0) return;
        MetalBuffer cmdBuf = (MetalBuffer) commands.buffer();
        MetalNative.passDrawIndexedIndirect(
            encHandle, activePrimitive, indexType, indexBuffer.handle(), 0L,
            cmdBuf.handle(), commands.offset(), drawCount, RenderPass.INDIRECT_INDEXED_DRAW_SIZE
        );
    }

    @Override
    public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        flushUniforms();
        if (drawCount <= 0) return;
        if (drawParameters.isDirect() && drawCount > 1) {
            long paramsAddr = MemoryUtil.memAddress(drawParameters);
            MetalNative.passMultiDraw(encHandle, activePrimitive, paramsAddr, drawCount, instanceCount, firstInstance);
            return;
        }
        int base = drawParameters.position();
        // Matches VkMultiDrawInfoEXT: (firstVertex, vertexCount)
        for (int i = 0; i < drawCount; i++) {
            int firstVertex = drawParameters.get(base + i * 2);
            int vertexCount = drawParameters.get(base + i * 2 + 1);
            if (vertexCount > 0) {
                MetalNative.passDraw(encHandle, activePrimitive, firstVertex, vertexCount, instanceCount, firstInstance);
            }
        }
    }

    @Override
    public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
        throw new UnsupportedOperationException("multiDrawDirectSeparate is not enabled on Metal backend");
    }

    @Override
    public void drawIndirect(GpuBufferSlice commands, int drawCount) {
        flushUniforms();
        if (drawCount <= 0) return;
        MetalBuffer cmdBuf = (MetalBuffer) commands.buffer();
        MetalNative.passDrawIndirect(
            encHandle, activePrimitive, cmdBuf.handle(), commands.offset(), drawCount, RenderPass.INDIRECT_DRAW_SIZE
        );
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        if (pool instanceof MetalFence.QueryPool qp) {
            qp.record(index);
        }
    }

    /** Expands a triangle fan into an indexed triangle list in transient UMA memory. */
    private void drawTriangleFan(
        MetalBuffer srcIdx, long srcByteOffset, int count, int instanceCount, int baseVertex, int firstInstance
    ) {
        int triangles = count - 2;
        if (triangles <= 0) return;
        var mapped = encoder.transientMemory().allocateGpuMapped((long) triangles * 3L * 4L, 4L, GpuBuffer.USAGE_INDEX);
        IntBuffer out = mapped.data().asIntBuffer();
        long addr = srcIdx != null ? srcIdx.contentsAddress() + srcByteOffset : 0L;
        for (int t = 0; t < triangles; t++) {
            out.put(fanIndex(srcIdx, addr, 0));
            out.put(fanIndex(srcIdx, addr, t + 1));
            out.put(fanIndex(srcIdx, addr, t + 2));
        }
        GpuBufferSlice slice = mapped.slice();
        MetalNative.passDrawIndexed(
            encHandle, MetalConst.PRIM_TRIANGLE, triangles * 3, MetalConst.INDEX_UINT32,
            ((MetalBuffer) slice.buffer()).handle(), slice.offset(), instanceCount, baseVertex, firstInstance
        );
    }

    private int fanIndex(MetalBuffer src, long addr, int i) {
        if (src == null) return i;
        return indexBytes == 4
            ? MemoryUtil.memGetInt(addr + (long) i * 4L)
            : Short.toUnsignedInt(MemoryUtil.memGetShort(addr + (long) i * 2L));
    }
}
