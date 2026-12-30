package dev.rhodium.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.joml.Vector4fc;

/**
 * Records GPU work into one {@code MTLCommandBuffer} per submit with:
 * <ul>
 *   <li>Automatic deferred-clear merging into the next render pass's {@code MTLLoadActionClear}</li>
 *   <li>Configurable frames-in-flight pacing (default 2 for 120 FPS throughput on Apple Silicon M4 Pro)</li>
 *   <li>GPU-safe deferred resource release queue</li>
 *   <li>Extended shaderpack primitives: hardware mipmap generation, compute dispatch, MetalFX upscaling,
 *       and custom MRT render passes</li>
 * </ul>
 */
public final class MetalCommandEncoder implements CommandEncoderBackend {
    private static final long SUBMIT_TIMEOUT_NS = 5_000_000_000L;
    private static final Integer FRAMES_IN_FLIGHT_OVERRIDE = Integer.getInteger("rhodium.framesInFlight");

    private static int framesInFlight() {
        if (FRAMES_IN_FLIGHT_OVERRIDE != null) {
            return Math.clamp(FRAMES_IN_FLIGHT_OVERRIDE, 1, 3);
        }
        return RhodiumCoreMod.config().framesInFlight();
    }

    private final MetalDevice device;
    private final MetalTransientMemory transientMemory;
    private final ArrayDeque<PendingDestroy> destroyQueue = new ArrayDeque<>();
    private List<MetalDestroyable> currentDestroys = new ArrayList<>();

    private long currentSubmitIndex = 1L;
    private long completedSubmitIndex = 0L;
    private long frameHandle = 0L;
    private long autoreleasePoolToken = 0L;
    private MetalRenderPass activePass;

    // Deferred whole-texture clears (merged directly into the next render pass loadAction when possible).
    private MetalTexture pendingColorClear;
    private final float[] pendingColorRgba = new float[4];
    private MetalTexture pendingDepthClear;
    private double pendingDepthValue = 1.0;

    private record PendingDestroy(long submitIndex, List<MetalDestroyable> items) {}

    public MetalCommandEncoder(MetalDevice device) {
        this.device = device;
        this.transientMemory = new MetalTransientMemory(device, this);
    }

    public long currentSubmitIndex() {
        return currentSubmitIndex;
    }

    public long completedSubmitIndex() {
        completedSubmitIndex = Math.max(completedSubmitIndex, MetalNative.contextCompletedSubmit(device.context()));
        return completedSubmitIndex;
    }

    public void deferDestroy(MetalDestroyable item) {
        if (item != null) {
            currentDestroys.add(item);
        }
    }

    /** Ensures an active MTLCommandBuffer exists for the current submit, flushing deferred clears first. */
    public long frame() {
        flushPendingClears();
        return rawFrame();
    }

    private long rawFrame() {
        if (frameHandle == 0L) {
            autoreleasePoolToken = MetalNative.poolPush();
            frameHandle = MetalNative.frameBegin(device.context());
            if (frameHandle == 0L) {
                throw new IllegalStateException("Failed to acquire MTLCommandBuffer from queue");
            }
        }
        return frameHandle;
    }

    private void flushPendingClears() {
        if (pendingColorClear != null) {
            MetalTexture tex = pendingColorClear;
            pendingColorClear = null;
            MetalNative.clearTexture(
                rawFrame(), tex.handle(), 0, 0,
                pendingColorRgba[0], pendingColorRgba[1], pendingColorRgba[2], pendingColorRgba[3],
                0.0, false
            );
        }
        if (pendingDepthClear != null) {
            MetalTexture tex = pendingDepthClear;
            pendingDepthClear = null;
            MetalNative.clearTexture(rawFrame(), tex.handle(), 0, 0, 0f, 0f, 0f, 0f, pendingDepthValue, true);
        }
    }

    private void ensureNotInPass(String action) {
        if (activePass != null) {
            throw new IllegalStateException("Cannot " + action + " while a render pass is active");
        }
    }

    public void waitForGpuIdle() {
        if (frameHandle != 0L) {
            submit();
        }
        long lastSubmitted = currentSubmitIndex - 1L;
        if (lastSubmitted > 0L) {
            MetalNative.contextWaitSubmit(device.context(), lastSubmitted, SUBMIT_TIMEOUT_NS);
            reclaimCompleted(completedSubmitIndex());
        }
    }

    private void reclaimCompleted(long completed) {
        while (!destroyQueue.isEmpty() && destroyQueue.peekFirst().submitIndex <= completed) {
            PendingDestroy batch = destroyQueue.removeFirst();
            for (MetalDestroyable d : batch.items) {
                d.destroyNow();
            }
        }
    }

    public void destroy() {
        waitForGpuIdle();
        transientMemory.destroy();
        for (MetalDestroyable d : currentDestroys) {
            d.destroyNow();
        }
        currentDestroys.clear();
        reclaimCompleted(Long.MAX_VALUE);
        if (autoreleasePoolToken != 0L) {
            MetalNative.poolPop(autoreleasePoolToken);
            autoreleasePoolToken = 0L;
        }
    }

    @Override
    public void submit() {
        ensureNotInPass("submit");
        flushPendingClears();

        long submitted = currentSubmitIndex;
        if (frameHandle != 0L) {
            MetalNative.frameCommit(frameHandle, submitted);
            frameHandle = 0L;
        } else {
            // Empty submit has no GPU work in flight, so mark it completed immediately for fences.
            completedSubmitIndex = Math.max(completedSubmitIndex, submitted);
        }
        if (autoreleasePoolToken != 0L) {
            MetalNative.poolPop(autoreleasePoolToken);
            autoreleasePoolToken = 0L;
        }

        if (!currentDestroys.isEmpty()) {
            destroyQueue.addLast(new PendingDestroy(submitted, currentDestroys));
            currentDestroys = new ArrayList<>();
        }

        // Pace CPU submission so we stay at most framesInFlight() ahead of the GPU.
        long waitTarget = submitted - framesInFlight();
        if (waitTarget > 0L && completedSubmitIndex() < waitTarget) {
            MetalNative.contextWaitSubmit(device.context(), waitTarget, SUBMIT_TIMEOUT_NS);
        }

        long completed = completedSubmitIndex();
        transientMemory.onSubmit(submitted, completed);
        reclaimCompleted(completed);
        device.reclaimTexelViews(completed);
        currentSubmitIndex++;
    }

    @Override
    public TransientMemory transientMemory() {
        return transientMemory;
    }

    @Override
    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        ensureNotInPass("createRenderPass");

        MetalPassLayout plan = MetalPassLayout.of(descriptor.layout());
        GpuTextureView first = descriptor.attachments().getFirst().textureView();
        int width = first.getWidth(0);
        int height = first.getHeight(0);

        if (isPartial(descriptor)) {
            clearRenderArea(descriptor);
        }

        long enc = beginSubpassEncoder(descriptor, plan, 0, width, height);
        boolean hasDepth = plan.encoderDepth(descriptor.layout(), 0) >= 0;
        activePass = new MetalRenderPass(device, this, descriptor, plan, enc, width, height, hasDepth);
        return activePass;
    }

    private static boolean isPartial(RenderPassDescriptor descriptor) {
        return descriptor.renderArea() != null
            && !descriptor.attachments().isEmpty()
            && !descriptor.renderArea().fillsTexture(descriptor.attachments().getFirst().textureView());
    }

    /** Clears only the renderArea scissor rect for partial passes (e.g. Minecraft's GUI item atlas). */
    private void clearRenderArea(RenderPassDescriptor descriptor) {
        RenderPass.RenderArea area = descriptor.renderArea();
        RenderPassDescriptor.Attachment depthAtt = null;
        for (var att : descriptor.attachments()) {
            if (att.clearValue() != null && !att.textureView().texture().getFormat().hasColorAspect()) {
                depthAtt = att;
            }
        }
        for (var att : descriptor.attachments()) {
            if (att.clearValue() == null || !att.textureView().texture().getFormat().hasColorAspect()) {
                continue;
            }
            boolean pairDepth = depthAtt != null && depthAtt.textureView().baseMipLevel() == att.textureView().baseMipLevel();
            Vector4fc c = att.clearValue().color();
            long cHandle = ((MetalTexture) att.textureView().texture()).handle();
            long dHandle = pairDepth ? ((MetalTexture) depthAtt.textureView().texture()).handle() : 0L;
            float dVal = pairDepth ? depthAtt.clearValue().depth() : 1.0f;
            MetalNative.clearRegion(
                frame(), cHandle, dHandle, att.textureView().baseMipLevel(),
                area.x(), area.y(), area.width(), area.height(),
                c != null ? c.x() : 0f, c != null ? c.y() : 0f, c != null ? c.z() : 0f, c != null ? c.w() : 0f, dVal
            );
            if (pairDepth) depthAtt = null;
        }
        if (depthAtt != null) {
            long dHandle = ((MetalTexture) depthAtt.textureView().texture()).handle();
            MetalNative.clearRegion(
                frame(), 0L, dHandle, depthAtt.textureView().baseMipLevel(),
                area.x(), area.y(), area.width(), area.height(),
                0f, 0f, 0f, 0f, depthAtt.clearValue().depth()
            );
        }
    }

    long beginSubpassEncoder(RenderPassDescriptor descriptor, MetalPassLayout plan, int subpass, int width, int height) {
        RenderPassLayout layout = descriptor.layout();
        List<RenderPassDescriptor.Attachment> atts = descriptor.attachments();
        int[] colorAttachments = plan.encoderColors(layout, subpass);
        int depthAttachment = plan.encoderDepth(layout, subpass);
        int[][] use = plan.isMerged() ? null : plan.attachmentUse(layout);
        boolean partial = isPartial(descriptor);

        int colorCount = colorAttachments.length;
        long[] colorTexs = new long[colorCount];
        int[] colorMips = new int[colorCount];
        int[] colorLoadOps = new int[colorCount];
        int[] colorStoreOps = new int[colorCount];
        float[] clearRgba = new float[Math.max(1, colorCount) * 4];

        for (int i = 0; i < colorCount; i++) {
            int a = colorAttachments[i];
            if (a < 0 || a >= atts.size()) continue;
            var att = atts.get(a);
            MetalTextureView view = (MetalTextureView) att.textureView();
            MetalTexture tex = view.metalTexture();
            colorTexs[i] = tex.handle();
            colorMips[i] = view.baseMipLevel();

            boolean firstUse = use == null || use[0][a] == subpass;
            boolean lastUse = use == null || use[1][a] == subpass;

            if (firstUse) {
                if (pendingColorClear == tex && tex.getMipLevels() == 1) {
                    pendingColorClear = null;
                    colorLoadOps[i] = MetalConst.LOAD_CLEAR;
                    System.arraycopy(pendingColorRgba, 0, clearRgba, i * 4, 4);
                } else if (att.clearValue() != null && att.clearValue().color() != null && !partial) {
                    Vector4fc c = att.clearValue().color();
                    colorLoadOps[i] = MetalConst.LOAD_CLEAR;
                    clearRgba[i * 4 + 0] = c.x();
                    clearRgba[i * 4 + 1] = c.y();
                    clearRgba[i * 4 + 2] = c.z();
                    clearRgba[i * 4 + 3] = c.w();
                } else if (!att.load() && !partial) {
                    colorLoadOps[i] = MetalConst.LOAD_DONT_CARE;
                } else {
                    colorLoadOps[i] = MetalConst.LOAD_LOAD;
                }
            } else {
                colorLoadOps[i] = MetalConst.LOAD_LOAD;
            }
            colorStoreOps[i] = (lastUse && !att.store() && !partial) ? MetalConst.STORE_DONT_CARE : MetalConst.STORE_STORE;
        }

        long depthTex = 0L;
        int depthLoadOp = MetalConst.LOAD_LOAD;
        int depthStoreOp = MetalConst.STORE_STORE;
        double clearDepth = 1.0;
        int stencilLoadOp = MetalConst.LOAD_DONT_CARE;
        int stencilStoreOp = MetalConst.STORE_DONT_CARE;
        int clearStencil = 0;

        if (depthAttachment >= 0 && depthAttachment < atts.size()) {
            var dAtt = atts.get(depthAttachment);
            MetalTextureView dView = (MetalTextureView) dAtt.textureView();
            MetalTexture dTex = dView.metalTexture();
            depthTex = dView.handle();
            boolean firstUse = use == null || use[0][depthAttachment] == subpass;
            boolean lastUse = use == null || use[1][depthAttachment] == subpass;

            if (firstUse) {
                if (pendingDepthClear == dTex && dTex.getMipLevels() == 1) {
                    pendingDepthClear = null;
                    depthLoadOp = MetalConst.LOAD_CLEAR;
                    clearDepth = pendingDepthValue;
                } else if (dAtt.clearValue() != null && !partial) {
                    depthLoadOp = MetalConst.LOAD_CLEAR;
                    clearDepth = dAtt.clearValue().depth();
                    stencilLoadOp = MetalConst.LOAD_CLEAR;
                    clearStencil = dAtt.clearValue().stencil() & 0xFF;
                } else if (!dAtt.load() && !partial) {
                    depthLoadOp = MetalConst.LOAD_DONT_CARE;
                } else {
                    depthLoadOp = MetalConst.LOAD_LOAD;
                }
            } else {
                depthLoadOp = MetalConst.LOAD_LOAD;
            }
            depthStoreOp = (lastUse && !dAtt.store() && !partial) ? MetalConst.STORE_DONT_CARE : MetalConst.STORE_STORE;
            stencilStoreOp = depthStoreOp;
        }

        flushPendingClears();

        long enc = MetalNative.passBegin(
            rawFrame(), colorTexs, colorMips, colorLoadOps, colorStoreOps, clearRgba,
            depthTex, depthLoadOp, depthStoreOp, clearDepth,
            stencilLoadOp, stencilStoreOp, clearStencil,
            width, height
        );
        if (enc == 0L) {
            throw new IllegalStateException("Failed to create MTLRenderCommandEncoder");
        }
        return enc;
    }

    @Override
    public void submitRenderPass() {
        if (activePass != null) {
            activePass.end();
            activePass = null;
        }
    }

    @Override
    public void clearColorTexture(GpuTexture texture, Vector4fc color) {
        ensureNotInPass("clearColorTexture");
        flushPendingColorClearIfDifferent((MetalTexture) texture);
        pendingColorClear = (MetalTexture) texture;
        pendingColorRgba[0] = color.x();
        pendingColorRgba[1] = color.y();
        pendingColorRgba[2] = color.z();
        pendingColorRgba[3] = color.w();
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTex, Vector4fc color, GpuTexture depthTex, double depth) {
        clearColorTexture(colorTex, color);
        clearDepthTexture(depthTex, depth);
    }

    @Override
    public void clearDepthTexture(GpuTexture texture, double depth) {
        ensureNotInPass("clearDepthTexture");
        if (pendingDepthClear != null && pendingDepthClear != texture) {
            flushPendingClears();
        }
        pendingDepthClear = (MetalTexture) texture;
        pendingDepthValue = depth;
    }

    @Override
    public void clearStencilTexture(GpuTexture texture, byte value) {
        ensureNotInPass("clearStencilTexture");
        MetalTexture tex = (MetalTexture) texture;
        long enc = MetalNative.passBegin(
            frame(), new long[0], new int[0], new int[0], new float[0],
            tex.handle(), MetalConst.LOAD_LOAD, 1.0, MetalConst.LOAD_CLEAR, value & 0xFF,
            tex.getWidth(0), tex.getHeight(0)
        );
        if (enc != 0L) {
            MetalNative.passEnd(enc);
        }
    }

    private void flushPendingColorClearIfDifferent(MetalTexture next) {
        if (pendingColorClear != null && pendingColorClear != next) {
            flushPendingClears();
        }
    }

    @Override
    public void writeToBuffer(GpuBufferSlice slice, ByteBuffer data) {
        ensureNotInPass("writeToBuffer");
        int len = data.remaining();
        if (len <= 0) return;
        GpuBufferSlice staged = transientMemory.uploadStaging(List.of(data), 16L, GpuBuffer.USAGE_COPY_SRC, 0L, 0L);
        copyToBuffer(staged, slice);
    }

    @Override
    public void copyToBuffer(GpuBufferSlice src, GpuBufferSlice dst) {
        ensureNotInPass("copyToBuffer");
        long size = Math.min(src.length(), dst.length());
        if (size <= 0) return;
        MetalBuffer srcBuf = (MetalBuffer) src.buffer();
        MetalBuffer dstBuf = (MetalBuffer) dst.buffer();
        dstBuf.recordPendingCopy(currentSubmitIndex, srcBuf, src.offset(), dst.offset(), size);
        MetalNative.blitCopyBuffer(
            rawFrame(),
            srcBuf.handle(), src.offset(),
            dstBuf.handle(), dst.offset(),
            size
        );
    }

    @Override
    public void writeToTexture(
        GpuTexture texture, ByteBuffer data, int mipLevel, int depthOrLayer, int x, int y, int width, int height
    ) {
        ensureNotInPass("writeToTexture");
        if (width <= 0 || height <= 0 || !data.hasRemaining()) return;
        MetalTexture tex = (MetalTexture) texture;
        int bpp = MetalConst.bytesPerPixel(tex.metalFormat());
        long bytesPerRow = (long) width * bpp;
        long bytesPerImage = bytesPerRow * height;
        GpuBufferSlice staged = transientMemory.uploadStaging(List.of(data), 16L, GpuBuffer.USAGE_COPY_SRC, 0L, 0L);
        MetalNative.blitBufferToTexture(
            frame(),
            ((MetalBuffer) staged.buffer()).handle(), staged.offset(), bytesPerRow, bytesPerImage,
            tex.handle(), mipLevel, depthOrLayer, x, y, 0, width, height, 1
        );
    }

    @Override
    public void copyBufferToTexture(
        GpuBufferSlice src, int sourceX, int sourceY, int sourceWidth, int sourceHeight,
        GpuTexture dst, int destinationX, int destinationY, int copyWidth, int copyHeight,
        int mipLevel, int arrayLayer
    ) {
        ensureNotInPass("copyBufferToTexture");
        if (copyWidth <= 0 || copyHeight <= 0) return;
        MetalTexture tex = (MetalTexture) dst;
        int bpp = dst.getFormat().blockSize();
        long rowBytes = (long) sourceWidth * bpp;
        long imgBytes = (long) sourceHeight * rowBytes;
        long skip = ((long) sourceX + (long) sourceY * sourceWidth) * bpp;
        MetalNative.blitBufferToTexture(
            frame(),
            ((MetalBuffer) src.buffer()).handle(), src.offset() + skip, rowBytes, imgBytes,
            tex.handle(), mipLevel, arrayLayer, destinationX, destinationY, 0, copyWidth, copyHeight, 1
        );
    }

    @Override
    public void copyTextureToBuffer(
        GpuTexture src, GpuBuffer dst, long dstOffset, int mipLevel, int x, int y, int width, int height
    ) {
        ensureNotInPass("copyTextureToBuffer");
        MetalTexture tex = (MetalTexture) src;
        int bpp = MetalConst.bytesPerPixel(tex.metalFormat());
        long rowBytes = (long) width * bpp;
        MetalNative.blitTextureToBuffer(
            frame(), tex.handle(), mipLevel, 0, x, y, width, height,
            ((MetalBuffer) dst).handle(), dstOffset, rowBytes
        );
    }

    @Override
    public void copyTextureToTexture(
        GpuTexture src, GpuTexture dst, int mipLevel, int dstX, int dstY, int srcX, int srcY, int width, int height
    ) {
        ensureNotInPass("copyTextureToTexture");
        MetalNative.blitTextureToTexture(
            frame(),
            ((MetalTexture) src).handle(), mipLevel, 0, srcX, srcY,
            ((MetalTexture) dst).handle(), mipLevel, 0, dstX, dstY,
            width, height
        );
    }

    @Override
    public GpuFence createFence() {
        return new MetalFence(this, device.context(), currentSubmitIndex);
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        if (pool instanceof MetalFence.QueryPool qp) {
            qp.record(index);
        }
    }

    // ---- Extended Shaderpack & MetalFX Operations ----

    public void generateMipmaps(MetalTexture texture) {
        ensureNotInPass("generateMipmaps");
        if (texture.getMipLevels() > 1) {
            MetalNative.blitGenerateMipmaps(frame(), texture.handle());
        }
    }

    public void clearStorageTexture(MetalTexture texture) {
        ensureNotInPass("clearStorageTexture");
        if (texture != null && !texture.isClosed()) {
            MetalNative.clearStorageTexture(frame(), texture.handle());
        }
    }

    public void fillBufferZero(MetalBuffer buffer, long offset, long size) {
        ensureNotInPass("fillBufferZero");
        if (buffer != null && !buffer.isClosed() && size > 0L) {
            MetalNative.blitFillBuffer(frame(), buffer.handle(), offset, size, 0);
        }
    }

    public void presentBlit(long drawableHandle, GpuTextureView sourceView, int width, int height, double minDurationSec) {
        ensureNotInPass("presentBlit");
        MetalTextureView mtv = (MetalTextureView) sourceView;
        MetalNative.presentBlit(frame(), drawableHandle, mtv.handle(), width, height, minDurationSec);
    }

    public boolean encodeMetalFxSpatial(MetalTexture inTex, MetalTexture outTex, int colorMode) {
        ensureNotInPass("encodeMetalFxSpatial");
        return device.upscaler().upscaleSpatial(
            frame(),
            inTex.handle(), inTex.getWidth(0), inTex.getHeight(0), inTex.metalFormat(),
            outTex.handle(), outTex.getWidth(0), outTex.getHeight(0), outTex.metalFormat(),
            colorMode
        );
    }

    public boolean encodeMetalFxTemporal(
        MetalTexture colorTex,
        MetalTexture depthTex,
        MetalTexture motionTex,
        MetalTexture reactiveTex,
        MetalTexture outTex,
        float jitterX,
        float jitterY,
        boolean depthReversed,
        boolean reset
    ) {
        ensureNotInPass("encodeMetalFxTemporal");
        return device.upscaler().upscaleTemporal(
            frame(),
            colorTex.handle(), colorTex.getWidth(0), colorTex.getHeight(0), colorTex.metalFormat(),
            depthTex.handle(), depthTex.metalFormat(),
            motionTex.handle(), motionTex.metalFormat(),
            reactiveTex != null ? reactiveTex.handle() : 0L,
            reactiveTex != null ? reactiveTex.metalFormat() : MetalConst.FMT_INVALID,
            outTex.handle(), outTex.getWidth(0), outTex.getHeight(0), outTex.metalFormat(),
            jitterX, jitterY, depthReversed, reset
        );
    }

    public boolean encodeMetalFxFrameGen(
        MetalTexture colorTex,
        MetalTexture prevColorTex,
        MetalTexture depthTex,
        MetalTexture motionTex,
        MetalTexture outTex,
        float deltaTime,
        float nearPlane,
        float farPlane,
        float fovDeg,
        float aspectRatio,
        boolean depthReversed,
        boolean reset
    ) {
        return encodeMetalFxFrameGen(
            colorTex, prevColorTex, depthTex, motionTex, outTex, null, false,
            deltaTime, nearPlane, farPlane, fovDeg, aspectRatio, depthReversed, reset
        );
    }

    public boolean encodeMetalFxFrameGen(
        MetalTexture colorTex,
        MetalTexture prevColorTex,
        MetalTexture depthTex,
        MetalTexture motionTex,
        MetalTexture outTex,
        MetalTexture uiTex,
        boolean uiComposited,
        float deltaTime,
        float nearPlane,
        float farPlane,
        float fovDeg,
        float aspectRatio,
        boolean depthReversed,
        boolean reset
    ) {
        ensureNotInPass("encodeMetalFxFrameGen");
        long uiHandle = uiTex != null ? uiTex.handle() : 0L;
        int uiFmt = uiTex != null ? uiTex.metalFormat() : MetalConst.FMT_INVALID;
        return device.upscaler().interpolateFrame(
            frame(),
            colorTex.handle(), prevColorTex.handle(),
            colorTex.getWidth(0), colorTex.getHeight(0), colorTex.metalFormat(),
            depthTex.handle(), depthTex.getWidth(0), depthTex.getHeight(0), depthTex.metalFormat(),
            motionTex.handle(), motionTex.metalFormat(),
            outTex.handle(), outTex.metalFormat(),
            uiHandle, uiFmt, uiComposited,
            deltaTime, nearPlane, farPlane, fovDeg, aspectRatio, depthReversed, reset
        );
    }

    public void presentBlitRaw(long drawableHandle, MetalTexture sourceTex, int width, int height, double minDurationSec) {
        ensureNotInPass("presentBlitRaw");
        MetalNative.presentBlit(frame(), drawableHandle, sourceTex.handle(), width, height, minDurationSec);
    }

    public void dispatchCompute(
        MetalComputePipeline pipeline,
        int groupsX,
        int groupsY,
        int groupsZ,
        long[] bufferHandles,
        long[] bufferOffsets,
        long[] textureHandles,
        long[] samplerHandles
    ) {
        ensureNotInPass("dispatchCompute");
        long enc = MetalNative.computeBegin(frame());
        if (enc == 0L) {
            throw new IllegalStateException("Failed to create MTLComputeCommandEncoder");
        }
        try {
            MetalNative.computeSetPipeline(enc, pipeline.handle());
            if (bufferHandles != null) {
                for (int i = 0; i < bufferHandles.length; i++) {
                    if (bufferHandles[i] != 0L) {
                        long off = (bufferOffsets != null && i < bufferOffsets.length) ? bufferOffsets[i] : 0L;
                        MetalNative.computeBindBuffer(enc, i, bufferHandles[i], off);
                    }
                }
            }
            if (textureHandles != null) {
                for (int i = 0; i < textureHandles.length; i++) {
                    if (textureHandles[i] != 0L) {
                        MetalNative.computeBindTexture(enc, i, textureHandles[i]);
                    }
                }
            }
            if (samplerHandles != null) {
                for (int i = 0; i < samplerHandles.length && i < MetalConst.MAX_SAMPLERS; i++) {
                    if (samplerHandles[i] != 0L) {
                        MetalNative.computeBindSampler(enc, i, samplerHandles[i]);
                    }
                }
            }
            MetalNative.computeDispatch(
                enc, groupsX, groupsY, groupsZ, pipeline.localSizeX(), pipeline.localSizeY(), pipeline.localSizeZ()
            );
        } finally {
            MetalNative.computeEnd(enc);
        }
    }

    // ---- Hardware Ray Tracing & MetalFX Ray-Tracing Denoiser ----

    public long buildBlas(
        MetalBuffer vertexBuf,
        long vertexOffset,
        int vertexStride,
        int vertexFormat,
        MetalBuffer indexBuf,
        long indexOffset,
        int indexType,
        int triangleCount,
        boolean opaque
    ) {
        ensureNotInPass("buildBlas");
        return MetalNative.accelBuildBlas(
            frame(),
            vertexBuf.handle(), vertexOffset, vertexStride, vertexFormat,
            indexBuf != null ? indexBuf.handle() : 0L, indexOffset, indexType,
            triangleCount, opaque
        );
    }

    public long buildTlas(
        long[] blasHandles,
        float[] transforms12,
        int[] masks,
        int[] userIds,
        int instanceCount
    ) {
        ensureNotInPass("buildTlas");
        return MetalNative.accelBuildTlas(frame(), blasHandles, transforms12, masks, userIds, instanceCount);
    }

    public void dispatchRayTracingCompute(
        MetalComputePipeline pipeline,
        int groupsX,
        int groupsY,
        int groupsZ,
        long tlasHandle,
        int tlasSlot,
        long[] residentResources,
        long[] bufferHandles,
        long[] bufferOffsets,
        long[] textureHandles,
        long[] samplerHandles
    ) {
        ensureNotInPass("dispatchRayTracingCompute");
        long enc = MetalNative.computeBegin(frame());
        if (enc == 0L) {
            throw new IllegalStateException("Failed to create MTLComputeCommandEncoder");
        }
        try {
            MetalNative.computeSetPipeline(enc, pipeline.handle());
            if (tlasHandle != 0L && tlasSlot >= 0) {
                MetalNative.computeBindAccel(enc, tlasSlot, tlasHandle);
            }
            if (residentResources != null) {
                for (long res : residentResources) {
                    if (res != 0L) {
                        MetalNative.computeUseResource(enc, res, false);
                    }
                }
            }
            if (bufferHandles != null) {
                for (int i = 0; i < bufferHandles.length; i++) {
                    if (bufferHandles[i] != 0L) {
                        long off = (bufferOffsets != null && i < bufferOffsets.length) ? bufferOffsets[i] : 0L;
                        MetalNative.computeBindBuffer(enc, i, bufferHandles[i], off);
                    }
                }
            }
            if (textureHandles != null) {
                for (int i = 0; i < textureHandles.length; i++) {
                    if (textureHandles[i] != 0L) {
                        MetalNative.computeBindTexture(enc, i, textureHandles[i]);
                    }
                }
            }
            if (samplerHandles != null) {
                for (int i = 0; i < samplerHandles.length && i < MetalConst.MAX_SAMPLERS; i++) {
                    if (samplerHandles[i] != 0L) {
                        MetalNative.computeBindSampler(enc, i, samplerHandles[i]);
                    }
                }
            }
            MetalNative.computeDispatch(
                enc, groupsX, groupsY, groupsZ, pipeline.localSizeX(), pipeline.localSizeY(), pipeline.localSizeZ()
            );
        } finally {
            MetalNative.computeEnd(enc);
        }
    }

    public boolean encodeMetalFxDenoised(
        MetalTexture colorTex,
        MetalTexture depthTex,
        MetalTexture motionTex,
        MetalTexture diffuseAlbedoTex,
        MetalTexture specularAlbedoTex,
        MetalTexture normalTex,
        MetalTexture roughnessTex,
        MetalTexture specularHitDistTex,
        MetalTexture reactiveTex,
        MetalTexture outTex,
        float[] worldToView16,
        float[] viewToClip16,
        float jitterX,
        float jitterY,
        boolean depthReversed,
        boolean reset
    ) {
        ensureNotInPass("encodeMetalFxDenoised");
        return device.upscaler().upscaleTemporalDenoised(
            frame(),
            colorTex.handle(), colorTex.getWidth(0), colorTex.getHeight(0), colorTex.metalFormat(),
            depthTex.handle(), depthTex.metalFormat(),
            motionTex.handle(), motionTex.metalFormat(),
            diffuseAlbedoTex.handle(), diffuseAlbedoTex.metalFormat(),
            specularAlbedoTex.handle(), specularAlbedoTex.metalFormat(),
            normalTex.handle(), normalTex.metalFormat(),
            roughnessTex.handle(), roughnessTex.metalFormat(),
            specularHitDistTex != null ? specularHitDistTex.handle() : 0L,
            specularHitDistTex != null ? specularHitDistTex.metalFormat() : MetalConst.FMT_INVALID,
            reactiveTex != null ? reactiveTex.handle() : 0L,
            reactiveTex != null ? reactiveTex.metalFormat() : MetalConst.FMT_INVALID,
            outTex.handle(), outTex.getWidth(0), outTex.getHeight(0), outTex.metalFormat(),
            worldToView16, viewToClip16, jitterX, jitterY, depthReversed, reset
        );
    }
}
