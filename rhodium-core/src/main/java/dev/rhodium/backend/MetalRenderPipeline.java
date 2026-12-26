package dev.rhodium.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import it.unimi.dsi.fastutil.bytes.ByteList;
import java.util.Arrays;
import java.util.List;

/**
 * Compiled native {@code id<MTLRenderPipelineState>} with lazy depth/depthless PSO variants,
 * merged-subpass tile-memory output/input remapping, triangle-fan topology flag, and uniform metadata.
 */
public final class MetalRenderPipeline implements BackendRenderPipeline {
    private final MetalDevice device;
    private final String name;
    private final long vertLibHandle;
    private final String vertEntry;
    private final long fragLibHandle;
    private final String fragEntry;
    private final int[] baseDesc;
    private final int layoutDepthFormat;
    private final int layoutStencilFormat;

    private long psoWithDepth;
    private long psoWithoutDepth;

    private final long depthStateHandle;
    private final int cullMode;
    private final boolean wireframe;
    private final float depthBiasConstant;
    private final float depthBiasSlope;
    private final int primitiveType;
    private final boolean triangleFan;
    private final int pushConstantSize;
    private final CompiledRenderPipeline.CreateInfo.Uniform[] uniforms;
    private final boolean[] tileInputs;
    private final int vertexStride0;
    private final List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribBindings;
    private final boolean blendEnabled;
    private final boolean additiveBlend;
    private final boolean depthWrite;
    private boolean closed;

    private MetalRenderPipeline(
        MetalDevice device,
        String name,
        long vertLibHandle,
        String vertEntry,
        long fragLibHandle,
        String fragEntry,
        int[] baseDesc,
        long initialPso,
        boolean initialHasDepth,
        long depthStateHandle,
        int cullMode,
        boolean wireframe,
        float depthBiasConstant,
        float depthBiasSlope,
        int primitiveType,
        boolean triangleFan,
        int pushConstantSize,
        CompiledRenderPipeline.CreateInfo.Uniform[] uniforms,
        boolean[] tileInputs,
        int vertexStride0,
        List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribBindings,
        boolean blendEnabled,
        boolean additiveBlend,
        boolean depthWrite
    ) {
        this.device = device;
        this.name = name;
        this.vertLibHandle = vertLibHandle;
        this.vertEntry = vertEntry;
        this.fragLibHandle = fragLibHandle;
        this.fragEntry = fragEntry;
        this.baseDesc = baseDesc;
        this.layoutDepthFormat = baseDesc != null && baseDesc.length > 1 ? baseDesc[1] : MetalConst.FMT_INVALID;
        this.layoutStencilFormat = baseDesc != null && baseDesc.length > 2 ? baseDesc[2] : MetalConst.FMT_INVALID;
        if (initialHasDepth) {
            this.psoWithDepth = initialPso;
        } else {
            this.psoWithoutDepth = initialPso;
        }
        this.depthStateHandle = depthStateHandle;
        this.cullMode = cullMode;
        this.wireframe = wireframe;
        this.depthBiasConstant = depthBiasConstant;
        this.depthBiasSlope = depthBiasSlope;
        this.primitiveType = primitiveType;
        this.triangleFan = triangleFan;
        this.pushConstantSize = pushConstantSize;
        this.uniforms = uniforms;
        this.tileInputs = tileInputs;
        this.vertexStride0 = vertexStride0;
        this.attribBindings = attribBindings != null ? List.copyOf(attribBindings) : List.of();
        this.blendEnabled = blendEnabled;
        this.additiveBlend = additiveBlend;
        this.depthWrite = depthWrite;
    }

    public static MetalRenderPipeline compile(MetalDevice device, CompiledRenderPipeline.CreateInfo info) {
        return compile(device, info, MetalConst.MATH_RELAXED);
    }

    public static MetalRenderPipeline compile(MetalDevice device, CompiledRenderPipeline.CreateInfo info, int mathMode) {
        SpvModule vertSpv = null;
        SpvModule fragSpv = null;
        for (SpvModule mod : info.shaders()) {
            if (mod.type() == ShaderType.VERTEX) vertSpv = mod;
            else if (mod.type() == ShaderType.FRAGMENT) fragSpv = mod;
        }
        if (vertSpv == null) {
            throw new IllegalArgumentException("RenderPipeline " + info.name() + " has no vertex shader");
        }

        RenderPassLayout.Subpass subpass = info.subpass();
        MetalPassLayout plan = MetalPassLayout.of(subpass.renderPassLayout());
        int[] outputSlots = plan.isMerged() ? plan.outputSlots(subpass) : null;
        int[] inputSlots = plan.isMerged() ? plan.inputSlots(subpass) : new int[0];

        boolean isPoints = info.primitiveTopology() == PrimitiveTopology.POINTS;
        boolean isFan = info.primitiveTopology() == PrimitiveTopology.TRIANGLE_FAN;

        int maxBinding = info.uniforms().size();
        for (var u : info.uniforms()) {
            maxBinding = Math.max(maxBinding, u.binding() + 1);
        }

        MetalShaderCompiler.Result vertRes = MetalShaderCompiler.translate(vertSpv, maxBinding, isPoints);
        long vertLib = MetalNative.libraryCreate(device.context(), vertRes.mslSource(), mathMode);

        long fragLib = 0L;
        String fragEntry = "";
        boolean success = false;
        try {
            if (fragSpv != null) {
                MetalShaderCompiler.Result fragRes = MetalShaderCompiler.translate(
                    fragSpv, maxBinding, isPoints, outputSlots, inputSlots
                );
                fragLib = MetalNative.libraryCreate(device.context(), fragRes.mslSource(), mathMode);
                fragEntry = fragRes.entryPoint();
            }

            int[] desc = packDescriptor(info, plan);
            boolean hasDepth = desc[1] != MetalConst.FMT_INVALID;
            long pso = MetalNative.pipelineCreate(
                device.context(), vertLib, vertRes.entryPoint(), fragLib, fragEntry, desc, info.name()
            );

            DepthStencilState ds = info.depthStencilState();
            int depthCompare = ds != null ? MetalFormatMapper.toCompareOp(ds.depthTest()) : MetalConst.COMPARE_ALWAYS;
            boolean depthWrite = ds != null && ds.writeDepth();
            long depthState = device.depthState(depthCompare, depthWrite);

            int cull = info.cull() ? MetalConst.CULL_BACK : MetalConst.CULL_NONE;
            boolean wire = info.polygonMode() == PolygonMode.WIREFRAME;
            float biasConst = ds != null ? ds.depthBiasConstant() : 0.0F;
            float biasSlope = ds != null ? ds.depthBiasScaleFactor() : 0.0F;

            int maxUniformSlot = 0;
            for (var u : info.uniforms()) {
                maxUniformSlot = Math.max(maxUniformSlot, u.binding() + 1);
            }
            CompiledRenderPipeline.CreateInfo.Uniform[] uArr = new CompiledRenderPipeline.CreateInfo.Uniform[maxUniformSlot];
            boolean[] tileInputs = new boolean[maxUniformSlot];
            for (var u : info.uniforms()) {
                int b = u.binding();
                if (b >= 0 && b < maxUniformSlot) {
                    uArr[b] = u;
                    if (plan.isMerged() && u.type() == UniformType.INPUT_ATTACHMENT) {
                        tileInputs[b] = true;
                    }
                }
            }

            int stride0 = 0;
            for (var vb : info.vertexBuffers()) {
                if (vb.bufferSlot() == 0) {
                    stride0 = vb.stride();
                    break;
                }
            }
            boolean blendEnabled = false;
            boolean additiveBlend = false;
            if (!info.colorTargetStates().isEmpty() && info.colorTargetStates().getFirst().blendFunction().isPresent()) {
                blendEnabled = true;
                BlendFunction bf = info.colorTargetStates().getFirst().blendFunction().get();
                int dstRgb = MetalFormatMapper.toBlendFactor(bf.color().destFactor());
                additiveBlend = dstRgb == MetalConst.BLEND_ONE;
            }

            success = true;
            return new MetalRenderPipeline(
                device,
                info.name(),
                vertLib,
                vertRes.entryPoint(),
                fragLib,
                fragEntry,
                desc,
                pso,
                hasDepth,
                depthState,
                cull,
                wire,
                biasConst,
                biasSlope,
                MetalFormatMapper.toPrimitive(info.primitiveTopology()),
                isFan,
                info.pushConstantsSize(),
                uArr,
                tileInputs,
                stride0,
                info.attribBindings(),
                blendEnabled,
                additiveBlend,
                depthWrite
            );
        } finally {
            if (!success) {
                MetalNative.release(vertLib);
                if (fragLib != 0L) MetalNative.release(fragLib);
            }
        }
    }

    /** Direct MSL pipeline builder used by shaderpack mods (e.g. Iridis) for fullscreen/shadow/MRT passes. */
    public static MetalRenderPipeline compileFromMsl(
        MetalDevice device,
        String name,
        String vertMsl,
        String vertEntry,
        String fragMsl,
        String fragEntry,
        int[] colorFormats,
        int depthFormat,
        boolean depthWrite,
        int depthCompare,
        int cullMode,
        int mathMode
    ) {
        return compileFromMslWithLayout(
            device, name, vertMsl, vertEntry, fragMsl, fragEntry,
            colorFormats, false, depthFormat, depthWrite, depthCompare, cullMode,
            null, null, mathMode
        );
    }

    public static final int BLEND_NONE = 0;
    public static final int BLEND_ALPHA = 1;
    public static final int BLEND_ADDITIVE = 2;
    public static final int BLEND_DEPTH_ONLY = -1;

    /**
     * Direct MSL pipeline builder supporting custom vertex descriptors (e.g. instanced MC 26.4
     * terrain chunks) and translucent alpha blending on attachment 0 for {@code gbuffers_water}.
     *
     * @param vertexBuffers flattened triples {@code [bufferSlot, stride, stepRate]}
     * @param vertexAttribs flattened quads {@code [location, MetalConst.VTX_*, offset, bufferSlot]}
     */
    public static MetalRenderPipeline compileFromMslWithLayout(
        MetalDevice device,
        String name,
        String vertMsl,
        String vertEntry,
        String fragMsl,
        String fragEntry,
        int[] colorFormats,
        boolean blendAttachment0,
        int depthFormat,
        boolean depthWrite,
        int depthCompare,
        int cullMode,
        int[] vertexBuffers,
        int[] vertexAttribs,
        int mathMode
    ) {
        return compileFromMslWithLayout(
            device, name, vertMsl, vertEntry, fragMsl, fragEntry,
            colorFormats, blendAttachment0 ? BLEND_ALPHA : BLEND_NONE,
            depthFormat, depthWrite, depthCompare, cullMode,
            vertexBuffers, vertexAttribs, mathMode
        );
    }

    /**
     * Direct MSL pipeline builder supporting custom vertex descriptors and configurable attachment 0
     * blending ({@link #BLEND_NONE}, {@link #BLEND_ALPHA}, {@link #BLEND_ADDITIVE}).
     */
    public static MetalRenderPipeline compileFromMslWithLayout(
        MetalDevice device,
        String name,
        String vertMsl,
        String vertEntry,
        String fragMsl,
        String fragEntry,
        int[] colorFormats,
        int blendMode0,
        int depthFormat,
        boolean depthWrite,
        int depthCompare,
        int cullMode,
        int[] vertexBuffers,
        int[] vertexAttribs,
        int mathMode
    ) {
        int colorCount = colorFormats != null ? Math.min(8, colorFormats.length) : 0;
        int[] perAttachment = null;
        if (blendMode0 == BLEND_DEPTH_ONLY && colorCount > 0) {
            perAttachment = new int[colorCount * 5];
            for (int i = 0; i < colorCount; i++) {
                perAttachment[i * 5] = -1; // Sentinel: MTLColorWriteMaskNone (in-pass depth prepass)
            }
        } else if (blendMode0 != BLEND_NONE && colorCount > 0) {
            perAttachment = new int[colorCount * 5];
            perAttachment[0] = 1;
            if (blendMode0 == BLEND_ADDITIVE) {
                perAttachment[1] = MetalConst.BLEND_SRC_ALPHA;
                perAttachment[2] = MetalConst.BLEND_ONE;
                perAttachment[3] = MetalConst.BLEND_ZERO;
                perAttachment[4] = MetalConst.BLEND_ONE;
            } else {
                perAttachment[1] = MetalConst.BLEND_SRC_ALPHA;
                perAttachment[2] = MetalConst.BLEND_ONE_MINUS_SRC_ALPHA;
                perAttachment[3] = MetalConst.BLEND_ONE;
                perAttachment[4] = MetalConst.BLEND_ONE_MINUS_SRC_ALPHA;
            }
        }
        return compileFromMslWithPerAttachmentBlend(
            device, name, vertMsl, vertEntry, fragMsl, fragEntry,
            colorFormats, perAttachment, depthFormat, depthWrite, depthCompare, cullMode,
            vertexBuffers, vertexAttribs, mathMode
        );
    }

    /**
     * Direct MSL pipeline builder supporting full per-attachment blend states
     * ({@code blendSpecs} packed as 5 ints per attachment:
     * {@code [enabled(0/1), srcRgb, dstRgb, srcAlpha, dstAlpha]}).
     */
    public static MetalRenderPipeline compileFromMslWithPerAttachmentBlend(
        MetalDevice device,
        String name,
        String vertMsl,
        String vertEntry,
        String fragMsl,
        String fragEntry,
        int[] colorFormats,
        int[] blendSpecs,
        int depthFormat,
        boolean depthWrite,
        int depthCompare,
        int cullMode,
        int[] vertexBuffers,
        int[] vertexAttribs,
        int mathMode
    ) {
        long vertLib = MetalNative.libraryCreate(device.context(), vertMsl, mathMode);
        long fragLib = 0L;
        try {
            if (fragMsl != null && !fragMsl.isEmpty()) {
                fragLib = MetalNative.libraryCreate(device.context(), fragMsl, mathMode);
            }
            int colorCount = colorFormats != null ? Math.min(8, colorFormats.length) : 0;
            int vbCount = vertexBuffers != null ? vertexBuffers.length / 3 : 0;
            int vaCount = vertexAttribs != null ? vertexAttribs.length / 4 : 0;
            int[] desc = new int[7 + colorCount * 9 + vbCount * 3 + vaCount * 4];
            desc[0] = colorCount;
            desc[1] = depthFormat;
            desc[2] = MetalConst.hasStencil(depthFormat) ? depthFormat : MetalConst.FMT_INVALID;
            desc[3] = vbCount;
            desc[4] = vaCount;
            desc[5] = 1;
            desc[6] = 3;
            boolean anyBlend = false;
            boolean anyAdditive = false;
            int idx = 7;
            for (int i = 0; i < colorCount; i++) {
                desc[idx + 0] = colorFormats[i];
                int bOff = i * 5;
                int mode = (blendSpecs != null && bOff + 4 < blendSpecs.length) ? blendSpecs[bOff] : 0;
                if (mode > 0) {
                    anyBlend = true;
                    if (blendSpecs[bOff + 2] == MetalConst.BLEND_ONE) anyAdditive = true;
                    desc[idx + 1] = 1;
                    desc[idx + 2] = MetalConst.BLEND_OP_ADD;
                    desc[idx + 3] = blendSpecs[bOff + 1];
                    desc[idx + 4] = blendSpecs[bOff + 2];
                    desc[idx + 5] = MetalConst.BLEND_OP_ADD;
                    desc[idx + 6] = blendSpecs[bOff + 3];
                    desc[idx + 7] = blendSpecs[bOff + 4];
                    desc[idx + 8] = 0xF;
                } else {
                    desc[idx + 1] = 0;
                    desc[idx + 8] = (mode < 0) ? 0 : 0xF; // mode < 0 -> MTLColorWriteMaskNone
                }
                idx += 9;
            }
            for (int b = 0; b < vbCount; b++) {
                desc[idx + 0] = MetalConst.VERTEX_BUFFER_BASE + vertexBuffers[b * 3 + 0];
                desc[idx + 1] = vertexBuffers[b * 3 + 1];
                desc[idx + 2] = vertexBuffers[b * 3 + 2];
                idx += 3;
            }
            for (int a = 0; a < vaCount; a++) {
                desc[idx + 0] = vertexAttribs[a * 4 + 0];
                desc[idx + 1] = vertexAttribs[a * 4 + 1];
                desc[idx + 2] = vertexAttribs[a * 4 + 2];
                desc[idx + 3] = MetalConst.VERTEX_BUFFER_BASE + vertexAttribs[a * 4 + 3];
                idx += 4;
            }
            long pso = MetalNative.pipelineCreate(
                device.context(), vertLib, vertEntry, fragLib, fragEntry != null ? fragEntry : "", desc, name
            );
            long depthState = device.depthState(depthCompare, depthWrite);
            return new MetalRenderPipeline(
                device, name, 0L, vertEntry, 0L, fragEntry != null ? fragEntry : "", null,
                pso, depthFormat != MetalConst.FMT_INVALID, depthState, cullMode, false, 0.0F, 0.0F,
                MetalConst.PRIM_TRIANGLE, false, 0,
                new CompiledRenderPipeline.CreateInfo.Uniform[0], new boolean[0],
                0, List.of(), anyBlend, anyAdditive, depthWrite
            );
        } finally {
            MetalNative.release(vertLib);
            if (fragLib != 0L) MetalNative.release(fragLib);
        }
    }

    private static int[] packDescriptor(CompiledRenderPipeline.CreateInfo info, MetalPassLayout plan) {
        RenderPassLayout.Subpass subpass = info.subpass();
        RenderPassLayout layout = subpass.renderPassLayout();
        List<GpuFormat> attachmentFormats = layout.attachmentFormats();
        List<ColorTargetState> colorStates = info.colorTargetStates();

        int colorCount;
        int[] slotPixelFormats;
        ColorTargetState[] slotStates;
        if (plan.isMerged()) {
            colorCount = plan.colorSlotCount();
            slotPixelFormats = new int[colorCount];
            slotStates = new ColorTargetState[colorCount];
            for (int s = 0; s < colorCount; s++) {
                slotPixelFormats[s] = MetalFormatMapper.toPixelFormat(plan.slotFormat(s));
                // Non-written slots in this subpass keep writeMask=0 so earlier subpasses' data stays intact.
                slotStates[s] = new ColorTargetState(java.util.Optional.empty(), ColorTargetState.WRITE_NONE);
            }
            int[] outSlots = plan.outputSlots(subpass);
            for (int i = 0; i < outSlots.length; i++) {
                int slot = outSlots[i];
                if (slot >= 0 && slot < colorCount) {
                    slotStates[slot] = i < colorStates.size() ? colorStates.get(i) : ColorTargetState.DEFAULT;
                }
            }
        } else {
            ByteList colorIndices = subpass.colorAttachments();
            colorCount = colorIndices.size();
            slotPixelFormats = new int[colorCount];
            slotStates = new ColorTargetState[colorCount];
            for (int i = 0; i < colorCount; i++) {
                int attIdx = colorIndices.getByte(i);
                GpuFormat gf = (attIdx >= 0 && attIdx < attachmentFormats.size())
                    ? attachmentFormats.get(attIdx) : GpuFormat.RGBA8_UNORM;
                slotPixelFormats[i] = MetalFormatMapper.toPixelFormat(gf);
                slotStates[i] = i < colorStates.size() ? colorStates.get(i) : ColorTargetState.DEFAULT;
            }
        }

        int depthIdx = plan.encoderDepth(layout, subpass.index());
        int depthFmt = MetalConst.FMT_INVALID;
        int stencilFmt = MetalConst.FMT_INVALID;
        if (depthIdx != RenderPassLayout.ATTACHMENT_UNUSED && depthIdx >= 0 && depthIdx < attachmentFormats.size()) {
            GpuFormat gf = attachmentFormats.get(depthIdx);
            int mf = MetalFormatMapper.toPixelFormat(gf);
            if (gf.hasDepthAspect()) depthFmt = mf;
            if (gf.hasStencilAspect()) stencilFmt = mf;
        }

        List<CompiledRenderPipeline.CreateInfo.VertexBuffer> vbs = info.vertexBuffers();
        List<CompiledRenderPipeline.CreateInfo.AttribBinding> vas = info.attribBindings();

        int[] desc = new int[7 + colorCount * 9 + vbs.size() * 3 + vas.size() * 4];
        desc[0] = colorCount;
        desc[1] = depthFmt;
        desc[2] = stencilFmt;
        desc[3] = vbs.size();
        desc[4] = vas.size();
        desc[5] = 1;
        desc[6] = 3;

        int idx = 7;
        for (int i = 0; i < colorCount; i++) {
            ColorTargetState cts = slotStates[i];
            desc[idx + 0] = slotPixelFormats[i];
            if (cts.blendFunction().isPresent()) {
                BlendFunction bf = cts.blendFunction().get();
                desc[idx + 1] = 1;
                desc[idx + 2] = MetalFormatMapper.toBlendOp(bf.color().op());
                desc[idx + 3] = MetalFormatMapper.toBlendFactor(bf.color().sourceFactor());
                desc[idx + 4] = MetalFormatMapper.toBlendFactor(bf.color().destFactor());
                desc[idx + 5] = MetalFormatMapper.toBlendOp(bf.alpha().op());
                desc[idx + 6] = MetalFormatMapper.toBlendFactor(bf.alpha().sourceFactor());
                desc[idx + 7] = MetalFormatMapper.toBlendFactor(bf.alpha().destFactor());
            } else {
                desc[idx + 1] = 0;
            }
            desc[idx + 8] = cts.writeMask() & 0xF;
            idx += 9;
        }

        for (var vb : vbs) {
            desc[idx + 0] = MetalConst.VERTEX_BUFFER_BASE + vb.bufferSlot();
            desc[idx + 1] = vb.stride();
            desc[idx + 2] = vb.stepRate();
            idx += 3;
        }

        for (var va : vas) {
            desc[idx + 0] = va.location();
            desc[idx + 1] = MetalFormatMapper.toVertexFormat(va.format());
            desc[idx + 2] = va.offset();
            desc[idx + 3] = MetalConst.VERTEX_BUFFER_BASE + va.bufferSlot();
            idx += 4;
        }
        return desc;
    }

    public long psoHandle() {
        return psoWithDepth != 0L ? psoWithDepth : psoWithoutDepth;
    }

    /** Returns a PSO whose depth attachment pixel format matches {@code passHasDepth}. */
    public synchronized long psoHandle(boolean passHasDepth) {
        if (passHasDepth) {
            if (psoWithDepth != 0L) return psoWithDepth;
            if (baseDesc == null || vertLibHandle == 0L) return psoWithoutDepth;
            int[] variant = baseDesc.clone();
            variant[1] = layoutDepthFormat != MetalConst.FMT_INVALID ? layoutDepthFormat : MetalConst.FMT_DEPTH32_FLOAT;
            variant[2] = layoutStencilFormat;
            psoWithDepth = MetalNative.pipelineCreate(
                device.context(), vertLibHandle, vertEntry, fragLibHandle, fragEntry, variant, name + "[depth]"
            );
            return psoWithDepth;
        } else {
            if (psoWithoutDepth != 0L) return psoWithoutDepth;
            if (baseDesc == null || vertLibHandle == 0L) return psoWithDepth;
            int[] variant = baseDesc.clone();
            variant[1] = MetalConst.FMT_INVALID;
            variant[2] = MetalConst.FMT_INVALID;
            psoWithoutDepth = MetalNative.pipelineCreate(
                device.context(), vertLibHandle, vertEntry, fragLibHandle, fragEntry, variant, name + "[nodepth]"
            );
            return psoWithoutDepth;
        }
    }

    public String name() { return name; }
    public long depthStateHandle() { return depthStateHandle; }
    public int cullMode() { return cullMode; }
    public boolean wireframe() { return wireframe; }
    public float depthBiasConstant() { return depthBiasConstant; }
    public float depthBiasSlope() { return depthBiasSlope; }
    public int primitiveType() { return primitiveType; }
    public boolean isTriangleFan() { return triangleFan; }
    public int pushConstantSize() { return pushConstantSize; }
    public int uniformCount() { return uniforms.length; }
    public int vertexStride0() { return vertexStride0; }
    public List<CompiledRenderPipeline.CreateInfo.AttribBinding> attribBindings() { return attribBindings; }
    public boolean isBlendEnabled() { return blendEnabled; }
    public boolean isAdditiveBlend() { return additiveBlend; }
    public boolean isDepthWrite() { return depthWrite; }

    public int findUniformIndex(String uniformName) {
        if (uniformName == null) return -1;
        for (int i = 0; i < uniforms.length; i++) {
            var u = uniforms[i];
            if (u != null && uniformName.equals(u.name())) {
                return i;
            }
        }
        return -1;
    }

    public boolean isTileInput(int index) {
        return index >= 0 && index < tileInputs.length && tileInputs[index];
    }

    public CompiledRenderPipeline.CreateInfo.Uniform uniform(int index) {
        return index >= 0 && index < uniforms.length ? uniforms[index] : null;
    }

    public UniformType uniformType(int index) {
        var u = uniform(index);
        return u != null ? u.type() : null;
    }

    public int uniformBinding(int index) {
        var u = uniform(index);
        return u != null ? u.binding() : index;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        long p1 = psoWithDepth;
        long p2 = psoWithoutDepth;
        long vl = vertLibHandle;
        long fl = fragLibHandle;
        psoWithDepth = 0L;
        psoWithoutDepth = 0L;
        device.encoder().deferDestroy(() -> {
            if (p1 != 0L) MetalNative.release(p1);
            if (p2 != 0L) MetalNative.release(p2);
            if (vl != 0L) MetalNative.release(vl);
            if (fl != 0L) MetalNative.release(fl);
        });
    }

    @Override
    public String toString() {
        return "MetalRenderPipeline[" + name + ", uniforms=" + Arrays.toString(uniforms) + "]";
    }
}
