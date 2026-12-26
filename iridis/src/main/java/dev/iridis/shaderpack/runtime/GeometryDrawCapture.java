package dev.iridis.shaderpack.runtime;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalRenderPass;
import dev.rhodium.backend.MetalRenderPipeline;
import dev.rhodium.backend.MetalTextureView;
import dev.rhodium.nativebridge.MetalConst;
import dev.iridis.shaderpack.pack.ShaderProperties;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

/**
 * Zero-rebuild Apple Silicon UMA geometry draw interceptor for non-terrain Minecraft 26.4 passes
 * (entities, block entities, particles, weather, beacon beams, outlines, and the first-person hand).
 *
 * <p>Intercepts vanilla {@link MetalRenderPass} draws inside scoped world/hand capture windows,
 * unpacks any {@code DefaultVertexFormat} straight from unified-memory {@link MetalBuffer} pointers
 * into Iridis's unified 128-byte vertex layout (with exact per-quad {@code mc_midTexCoord},
 * {@code at_tangent}, normalized {@code lmCoord}, and {@code UV1} overlay {@code entityColor}), and
 * stores self-contained replay commands safe across {@code StagedVertexBuffer} pool recycling.
 */
public final class GeometryDrawCapture implements MetalDevice.DrawInterceptor {
    /** Unified 128-byte (32 floats) per-vertex layout for all generic shaderpack G-buffer stages. */
    public static final int VERTEX_FLOATS = 32;
    public static final int VERTEX_STRIDE_BYTES = VERTEX_FLOATS * 4;

    public static final int[] GENERIC_VBS = { 0, VERTEX_STRIDE_BYTES, 0 };
    public static final int[] GENERIC_VAS = {
        0, MetalConst.VTX_FLOAT4, 0,   0, // iridis_Vertex
        1, MetalConst.VTX_FLOAT4, 16,  0, // iridis_Color
        2, MetalConst.VTX_FLOAT4, 32,  0, // iridis_TexCoord0
        3, MetalConst.VTX_FLOAT4, 48,  0, // iridis_TexCoord1
        4, MetalConst.VTX_FLOAT3, 64,  0, // iridis_Normal
        5, MetalConst.VTX_FLOAT4, 80,  0, // mc_Entity
        6, MetalConst.VTX_FLOAT4, 96,  0, // mc_midTexCoord
        7, MetalConst.VTX_FLOAT4, 112, 0  // at_tangent
    };

    public enum Scope {
        NONE,
        WORLD_OPAQUE,
        WORLD_TRANSLUCENT,
        WORLD_WEATHER,
        HAND,
        SHADOW_PLAYER
    }

    public enum Category {
        ENTITY,
        BLOCK_ENTITY,
        PARTICLE,
        WEATHER,
        HAND,
        BEACON_BEAM,
        LIGHTNING,
        ARMOR_GLINT,
        SPIDER_EYES,
        DAMAGED_BLOCK,
        LINE,
        BASIC
    }

    private static final Vector4f ZERO_ENTITY_COLOR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);

    public record CapturedDraw(
        Category category,
        boolean translucent,
        boolean additive,
        boolean depthWrite,
        int cullMode,
        int primitiveType,
        int vertexCount,
        int vertexPoolOffset,
        Matrix4f modelViewMat,
        Matrix4f textureMat,
        long tex0Handle,
        boolean tex0Repeat,
        boolean tex0Linear,
        long lightmapHandle,
        Vector4f entityColor,
        int entityId,
        int blockEntityId,
        int currentItemId,
        int renderStage
    ) {}

    private Scope scope = Scope.NONE;
    private String activeFeatureType = "";
    private long targetColorHandle = 0L;
    private boolean suppressVanillaShadows = false;
    private ShaderProperties activeProperties;
    private int handItemId = 0;

    // Zero-GC reusable per-frame vertex pool (grown geometrically, reset to 0 each frame).
    private float[] vertexPool = new float[65536];
    private int vertexPoolFloatsUsed = 0;

    private final List<CapturedDraw> worldOpaqueDraws = new ArrayList<>();
    private final List<CapturedDraw> worldTranslucentDraws = new ArrayList<>();
    private final List<CapturedDraw> handOpaqueDraws = new ArrayList<>();
    private final List<CapturedDraw> handTranslucentDraws = new ArrayList<>();
    private final List<CapturedDraw> playerShadowDraws = new ArrayList<>();

    public void beginFrame(long mainColorTexHandle, boolean suppressVanillaShadows, ShaderProperties props) {
        this.targetColorHandle = mainColorTexHandle;
        this.suppressVanillaShadows = suppressVanillaShadows;
        this.activeProperties = props;
        this.scope = Scope.NONE;
        this.activeFeatureType = "";
        this.handItemId = 0;
        this.vertexPoolFloatsUsed = 0;
        worldOpaqueDraws.clear();
        worldTranslucentDraws.clear();
        handOpaqueDraws.clear();
        handTranslucentDraws.clear();
        playerShadowDraws.clear();
    }

    public float[] vertexPool() {
        return vertexPool;
    }

    private int reservePoolFloats(int neededFloats) {
        int start = vertexPoolFloatsUsed;
        int end = start + neededFloats;
        if (end > vertexPool.length) {
            int newCap = Math.max(end, vertexPool.length * 2);
            vertexPool = Arrays.copyOf(vertexPool, newCap);
        }
        vertexPoolFloatsUsed = end;
        return start;
    }

    public void setScope(Scope scope) {
        this.scope = scope != null ? scope : Scope.NONE;
    }

    public Scope scope() {
        return scope;
    }

    public void setActiveFeatureType(String featureTypeName) {
        this.activeFeatureType = featureTypeName != null ? featureTypeName.toLowerCase() : "";
    }

    public void setHandItemId(int itemId) {
        this.handItemId = itemId;
    }

    public List<CapturedDraw> worldOpaqueDraws() { return worldOpaqueDraws; }
    public List<CapturedDraw> worldTranslucentDraws() { return worldTranslucentDraws; }
    public List<CapturedDraw> handOpaqueDraws() { return handOpaqueDraws; }
    public List<CapturedDraw> handTranslucentDraws() { return handTranslucentDraws; }
    public List<CapturedDraw> playerShadowDraws() { return playerShadowDraws; }

    public void clearHandDraws() {
        handOpaqueDraws.clear();
        handTranslucentDraws.clear();
    }

    public void clearPlayerShadowDraws() {
        playerShadowDraws.clear();
    }

    @Override
    public boolean onDraw(
        MetalRenderPass pass,
        boolean indexed,
        int count,
        int instanceCount,
        int firstIndexOrVertex,
        int vertexOffset,
        int firstInstance
    ) {
        if (scope == Scope.NONE || count <= 0) {
            return false;
        }
        // Only intercept draws targeting Minecraft's mainRenderTarget color buffer.
        if (targetColorHandle != 0L && pass.primaryColorTextureHandle() != targetColorHandle) {
            return false;
        }

        MetalRenderPipeline pipe = pass.activePipeline();
        if (pipe == null) return false;
        String pipeName = pipe.name() != null ? pipe.name().toLowerCase() : "";
        String pipePath = pipeName.contains("/") ? pipeName.substring(pipeName.lastIndexOf('/') + 1) : pipeName;

        // Suppress vanilla blob entity shadows when real shaderpack shadow maps are active.
        if (suppressVanillaShadows && (activeFeatureType.contains("shadow") || pipePath.contains("entity_shadow"))) {
            return true;
        }

        // Skip sky/cloud/terrain draws if any appear inside a feature scope.
        if (pipePath.contains("terrain") || pipePath.contains("sky") || pipePath.contains("clouds")
            || pipePath.contains("stars") || pipePath.contains("celestial") || pipePath.contains("sunrise")) {
            return false;
        }

        long currentSubmit = pass.encoder().currentSubmitIndex();
        MetalBuffer vb = pass.boundVertexBuffer(0);
        if (vb == null || vb.isClosed()) {
            return false;
        }
        int stride = pipe.vertexStride0();
        if (stride < 12) {
            return false;
        }
        long vbOff = pass.boundVertexOffset(0);
        long vbBaseAddr = vb.resolveReadableAddress(currentSubmit, vbOff, stride);
        long vbRemainingBytes = vb.resolveReadableSpan(currentSubmit, vbOff, stride);
        if (vbBaseAddr == 0L || vbRemainingBytes < stride) {
            return false;
        }

        // Resolve vertex attribute byte offsets by GpuFormat (handles every MC 26.4 DefaultVertexFormat).
        int posOff = -1, colOff = -1, uv0Off = -1, uv1Off = -1, uv2Off = -1, normOff = -1;
        for (CompiledRenderPipeline.CreateInfo.AttribBinding ab : pipe.attribBindings()) {
            if (ab.bufferSlot() != 0) continue;
            GpuFormat fmt = ab.format();
            if (fmt == GpuFormat.RGB32_FLOAT && posOff < 0) {
                posOff = ab.offset();
            } else if (fmt == GpuFormat.RGBA8_UNORM && colOff < 0) {
                colOff = ab.offset();
            } else if (fmt == GpuFormat.RG32_FLOAT && uv0Off < 0) {
                uv0Off = ab.offset();
            } else if (fmt == GpuFormat.RG16_SINT) {
                if (uv2Off < 0) {
                    uv2Off = ab.offset();
                } else {
                    // Two RG16_SINT attributes: first is UV1 (overlay), second is UV2 (lightmap).
                    uv1Off = uv2Off;
                    uv2Off = ab.offset();
                }
            } else if (fmt == GpuFormat.RGBA8_SNORM && normOff < 0) {
                normOff = ab.offset();
            }
        }
        if (posOff < 0) {
            return false;
        }

        // Read DynamicTransforms UBO from Apple Silicon UMA (std140: mat4 MV, mat4 TexMat, vec4 ColorMod, vec3 Offset).
        Matrix4f modelView = new Matrix4f();
        Matrix4f textureMat = new Matrix4f();
        float modR = 1.0f, modG = 1.0f, modB = 1.0f, modA = 1.0f;
        float offX = 0.0f, offY = 0.0f, offZ = 0.0f;
        Object dynObj = pass.boundUniform("DynamicTransforms");
        if (dynObj instanceof GpuBufferSlice slice && slice.buffer() instanceof MetalBuffer mb
            && !mb.isClosed() && slice.length() >= 156L) {
            long dynAddr = mb.resolveReadableAddress(currentSubmit, slice.offset(), 156L);
            if (dynAddr != 0L) {
                ByteBuffer bb = MemoryUtil.memByteBuffer(dynAddr, 160).order(ByteOrder.LITTLE_ENDIAN);
                modelView.set(0, bb);
                textureMat.set(64, bb);
                modR = bb.getFloat(128);
                modG = bb.getFloat(132);
                modB = bb.getFloat(136);
                modA = bb.getFloat(140);
                offX = bb.getFloat(144);
                offY = bb.getFloat(148);
                offZ = bb.getFloat(152);
            }
        }

        long tex0Handle = 0L;
        boolean tex0Repeat = false;
        boolean tex0Linear = false;
        String tex0Label = "";
        Object s0 = pass.boundUniform("Sampler0");
        if (s0 instanceof TextureViewAndSampler tvs && tvs.view() instanceof MetalTextureView tv && !tv.isClosed()) {
            tex0Handle = tv.handle();
            tex0Label = tv.metalTexture().getLabel() != null ? tv.metalTexture().getLabel().toLowerCase() : "";
            if (tvs.sampler() != null) {
                tex0Repeat = tvs.sampler().getAddressModeU() == AddressMode.REPEAT
                    || tvs.sampler().getAddressModeV() == AddressMode.REPEAT;
                tex0Linear = tvs.sampler().getMagFilter() == FilterMode.LINEAR;
            }
        } else if (s0 instanceof MetalTextureView tv && !tv.isClosed()) {
            tex0Handle = tv.handle();
            tex0Label = tv.metalTexture().getLabel() != null ? tv.metalTexture().getLabel().toLowerCase() : "";
        }

        long lightmapHandle = 0L;
        Object s2 = pass.boundUniform("Sampler2");
        if (s2 instanceof TextureViewAndSampler tvs && tvs.view() instanceof MetalTextureView tv && !tv.isClosed()) {
            lightmapHandle = tv.handle();
        } else if (s2 instanceof MetalTextureView tv && !tv.isClosed()) {
            lightmapHandle = tv.handle();
        }

        // Resolve index stream (transparently reads fresh staged bytes if an unsubmitted copyToBuffer targeted ib).
        MetalBuffer ib = indexed ? pass.indexBuffer() : null;
        if (indexed && (ib == null || ib.isClosed())) {
            return false;
        }
        int idxBytes = pass.indexBytes();
        long ibNeeded = indexed ? (long) (firstIndexOrVertex + count) * idxBytes : 0L;
        long ibBaseAddr = indexed ? ib.resolveReadableAddress(currentSubmit, 0L, ibNeeded) : 0L;
        long ibSize = indexed ? ib.resolveReadableSpan(currentSubmit, 0L, ibNeeded) : 0L;
        if (indexed && ibBaseAddr == 0L) {
            return false;
        }
        int maxVertIndex = (int) (vbRemainingBytes / stride) - 1;
        if (maxVertIndex < 0) return false;

        int prim = pipe.primitiveType();
        if (prim != MetalConst.PRIM_TRIANGLE && prim != MetalConst.PRIM_LINE && prim != MetalConst.PRIM_LINE_STRIP) {
            return false;
        }

        // Classify category, stage, and semantic IDs using the pipeline path (after "minecraft:pipeline/").
        if (scope == Scope.SHADOW_PLAYER && prim != MetalConst.PRIM_TRIANGLE) {
            return true;
        }
        Category cat = scope == Scope.SHADOW_PLAYER ? Category.ENTITY : classifyCategory(pipePath, tex0Label, prim);
        if (scope == Scope.SHADOW_PLAYER && (pipePath.contains("shadow") || pipePath.contains("text") || pipePath.contains("glint"))) {
            return true;
        }
        boolean isTranslucent = scope == Scope.WORLD_TRANSLUCENT
            || scope == Scope.WORLD_WEATHER
            || pipe.isBlendEnabled()
            || cat == Category.WEATHER
            || cat == Category.BEACON_BEAM
            || cat == Category.LIGHTNING
            || cat == Category.ARMOR_GLINT
            || cat == Category.SPIDER_EYES;
        boolean isAdditive = pipe.isAdditiveBlend()
            || cat == Category.ARMOR_GLINT
            || cat == Category.SPIDER_EYES
            || cat == Category.LIGHTNING;
        int renderStage = resolveRenderStage(cat, isTranslucent);
        int blockEntityId = resolveBlockEntityId(cat, pipePath, tex0Label);
        int entityId;
        if (scope == Scope.SHADOW_PLAYER) {
            entityId = resolveEntityId("minecraft:player", 50016);
        } else if (cat == Category.LIGHTNING) {
            entityId = resolveEntityId("minecraft:lightning_bolt", 50004);
        } else {
            entityId = -1;
        }
        int currentItemId = (cat == Category.HAND) ? handItemId : 0;
        boolean emissivePipeline = pipePath.contains("emissive") || pipePath.contains("eyes")
            || pipePath.contains("beacon") || pipePath.contains("lightning") || pipePath.contains("glint");

        // Build flattened non-indexed triangle/line vertices directly inside the reusable frame vertex pool.
        int outVerts;
        int outPrim;
        if (prim == MetalConst.PRIM_LINE_STRIP) {
            int segs = Math.max(0, count - 1);
            outVerts = segs * 2;
            outPrim = MetalConst.PRIM_LINE;
        } else if (prim == MetalConst.PRIM_LINE) {
            outVerts = (count / 2) * 2;
            outPrim = MetalConst.PRIM_LINE;
        } else {
            outVerts = (count / 3) * 3;
            outPrim = MetalConst.PRIM_TRIANGLE;
        }
        if (outVerts <= 0) return true;

        int poolFloatOffset = reservePoolFloats(outVerts * VERTEX_FLOATS);
        float[] out = this.vertexPool;
        Vector4f entityColor = ZERO_ENTITY_COLOR;
        boolean sampledOverlay = false;

        if (outPrim == MetalConst.PRIM_LINE) {
            int dstIdx = 0;
            if (prim == MetalConst.PRIM_LINE_STRIP) {
                for (int i = 0; i + 1 < count; i++) {
                    int vi0 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i, vertexOffset, maxVertIndex);
                    int vi1 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 1, vertexOffset, maxVertIndex);
                    writeVertex(out, poolFloatOffset, dstIdx++, vbBaseAddr + (long) vi0 * stride, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, blockEntityId);
                    writeVertex(out, poolFloatOffset, dstIdx++, vbBaseAddr + (long) vi1 * stride, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, blockEntityId);
                }
            } else {
                for (int i = 0; i + 1 < count; i += 2) {
                    int vi0 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i, vertexOffset, maxVertIndex);
                    int vi1 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 1, vertexOffset, maxVertIndex);
                    writeVertex(out, poolFloatOffset, dstIdx++, vbBaseAddr + (long) vi0 * stride, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, blockEntityId);
                    writeVertex(out, poolFloatOffset, dstIdx++, vbBaseAddr + (long) vi1 * stride, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, blockEntityId);
                }
            }
        } else {
            int i = 0;
            int dstVert = 0;
            while (i + 2 < count) {
                int v0 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i, vertexOffset, maxVertIndex);
                int v1 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 1, vertexOffset, maxVertIndex);
                int v2 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 2, vertexOffset, maxVertIndex);

                if (!sampledOverlay && uv1Off >= 0) {
                    sampledOverlay = true;
                    long addr0 = vbBaseAddr + (long) v0 * stride + uv1Off;
                    short ou = MemoryUtil.memGetShort(addr0);
                    short ov = MemoryUtil.memGetShort(addr0 + 2);
                    if (ov < 8) {
                        // Entity hurt flash (MC OverlayTexture row 3 = red tint)
                        entityColor = new Vector4f(1.0f, 0.0f, 0.0f, 0.45f);
                    } else if (ou > 0) {
                        // White flash (Creeper ignition / TNT flash)
                        entityColor = new Vector4f(1.0f, 1.0f, 1.0f, Math.min(1.0f, ou / 15.0f));
                    }
                }

                // Fast path: standard MC quad triangulation (0,1,2, 0,2,3) -> exact 4-corner mc_midTexCoord + tangent!
                boolean isQuad = false;
                int v3 = v2;
                if (i + 5 < count) {
                    int n0 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 3, vertexOffset, maxVertIndex);
                    int n1 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 4, vertexOffset, maxVertIndex);
                    int n2 = resolveVertexIndex(indexed, ibBaseAddr, ibSize, idxBytes, firstIndexOrVertex + i + 5, vertexOffset, maxVertIndex);
                    if (n0 == v0 && n1 == v2) {
                        isQuad = true;
                        v3 = n2;
                    }
                }

                long a0 = vbBaseAddr + (long) v0 * stride;
                long a1 = vbBaseAddr + (long) v1 * stride;
                long a2 = vbBaseAddr + (long) v2 * stride;
                long a3 = vbBaseAddr + (long) v3 * stride;

                float p0x = MemoryUtil.memGetFloat(a0 + posOff), p0y = MemoryUtil.memGetFloat(a0 + posOff + 4), p0z = MemoryUtil.memGetFloat(a0 + posOff + 8);
                float p1x = MemoryUtil.memGetFloat(a1 + posOff), p1y = MemoryUtil.memGetFloat(a1 + posOff + 4), p1z = MemoryUtil.memGetFloat(a1 + posOff + 8);
                float p2x = MemoryUtil.memGetFloat(a2 + posOff), p2y = MemoryUtil.memGetFloat(a2 + posOff + 4), p2z = MemoryUtil.memGetFloat(a2 + posOff + 8);

                float e1x = p1x - p0x, e1y = p1y - p0y, e1z = p1z - p0z;
                float e2x = p2x - p0x, e2y = p2y - p0y, e2z = p2z - p0z;
                float fnx = e1y * e2z - e1z * e2y;
                float fny = e1z * e2x - e1x * e2z;
                float fnz = e1x * e2y - e1y * e2x;
                float fnLen = (float) Math.sqrt(fnx * fnx + fny * fny + fnz * fnz);
                if (fnLen > 1e-6f) {
                    fnx /= fnLen; fny /= fnLen; fnz /= fnLen;
                } else {
                    fnx = 0.0f; fny = 1.0f; fnz = 0.0f;
                }

                float midU = 0.0f, midV = 0.0f;
                float tx = 1.0f, ty = 0.0f, tz = 0.0f, handed = 1.0f;
                if (uv0Off >= 0) {
                    float u0 = MemoryUtil.memGetFloat(a0 + uv0Off), w0 = MemoryUtil.memGetFloat(a0 + uv0Off + 4);
                    float u1 = MemoryUtil.memGetFloat(a1 + uv0Off), w1 = MemoryUtil.memGetFloat(a1 + uv0Off + 4);
                    float u2 = MemoryUtil.memGetFloat(a2 + uv0Off), w2 = MemoryUtil.memGetFloat(a2 + uv0Off + 4);
                    if (isQuad) {
                        float u3 = MemoryUtil.memGetFloat(a3 + uv0Off), w3 = MemoryUtil.memGetFloat(a3 + uv0Off + 4);
                        midU = (u0 + u1 + u2 + u3) * 0.25f;
                        midV = (w0 + w1 + w2 + w3) * 0.25f;
                    } else {
                        midU = (u0 + u1 + u2) / 3.0f;
                        midV = (w0 + w1 + w2) / 3.0f;
                    }
                    float du1 = u1 - u0, dv1 = w1 - w0;
                    float du2 = u2 - u0, dv2 = w2 - w0;
                    float det = du1 * dv2 - du2 * dv1;
                    if (Math.abs(det) > 1e-8f) {
                        float invDet = 1.0f / det;
                        tx = (e1x * dv2 - e2x * dv1) * invDet;
                        ty = (e1y * dv2 - e2y * dv1) * invDet;
                        tz = (e1z * dv2 - e2z * dv1) * invDet;
                        float bx = (e2x * du1 - e1x * du2) * invDet;
                        float by = (e2y * du1 - e1y * du2) * invDet;
                        float bz = (e2z * du1 - e1z * du2) * invDet;
                        float tLen = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
                        if (tLen > 1e-6f) {
                            tx /= tLen; ty /= tLen; tz /= tLen;
                            // cross(T, N) dot B
                            float cx = ty * fnz - tz * fny;
                            float cy = tz * fnx - tx * fnz;
                            float cz = tx * fny - ty * fnx;
                            handed = (cx * bx + cy * by + cz * bz) < 0.0f ? -1.0f : 1.0f;
                        } else {
                            tx = 1.0f; ty = 0.0f; tz = 0.0f;
                        }
                    } else if (Math.abs(fny) < 0.9f) {
                        // Fallback orthogonal tangent for degenerate UVs
                        tx = -fnz; ty = 0.0f; tz = fnx;
                        float tLen = (float) Math.sqrt(tx * tx + tz * tz);
                        if (tLen > 1e-6f) { tx /= tLen; tz /= tLen; }
                    }
                }

                writeVertex(out, poolFloatOffset, dstVert++, a0, posOff, colOff, uv0Off, uv2Off, normOff,
                    offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, fnx, fny, fnz, midU, midV, tx, ty, tz, handed, blockEntityId);
                writeVertex(out, poolFloatOffset, dstVert++, a1, posOff, colOff, uv0Off, uv2Off, normOff,
                    offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, fnx, fny, fnz, midU, midV, tx, ty, tz, handed, blockEntityId);
                writeVertex(out, poolFloatOffset, dstVert++, a2, posOff, colOff, uv0Off, uv2Off, normOff,
                    offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, fnx, fny, fnz, midU, midV, tx, ty, tz, handed, blockEntityId);
                if (isQuad) {
                    writeVertex(out, poolFloatOffset, dstVert++, a0, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, fnx, fny, fnz, midU, midV, tx, ty, tz, handed, blockEntityId);
                    writeVertex(out, poolFloatOffset, dstVert++, a2, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, fnx, fny, fnz, midU, midV, tx, ty, tz, handed, blockEntityId);
                    writeVertex(out, poolFloatOffset, dstVert++, a3, posOff, colOff, uv0Off, uv2Off, normOff,
                        offX, offY, offZ, modR, modG, modB, modA, emissivePipeline, fnx, fny, fnz, midU, midV, tx, ty, tz, handed, blockEntityId);
                    i += 6;
                } else {
                    i += 3;
                }
            }
        }

        CapturedDraw draw = new CapturedDraw(
            cat,
            isTranslucent,
            isAdditive,
            pipe.isDepthWrite(),
            pipe.cullMode(),
            outPrim,
            outVerts,
            poolFloatOffset,
            modelView,
            textureMat,
            tex0Handle,
            tex0Repeat || cat == Category.WEATHER || cat == Category.ARMOR_GLINT,
            tex0Linear || cat == Category.ARMOR_GLINT,
            lightmapHandle,
            entityColor,
            entityId,
            blockEntityId,
            currentItemId,
            renderStage
        );

        if (scope == Scope.SHADOW_PLAYER) {
            playerShadowDraws.add(draw);
        } else if (scope == Scope.HAND) {
            if (isTranslucent) handTranslucentDraws.add(draw);
            else handOpaqueDraws.add(draw);
        } else {
            if (isTranslucent) worldTranslucentDraws.add(draw);
            else worldOpaqueDraws.add(draw);
        }
        return true;
    }

    private Category classifyCategory(String pipePath, String tex0Label, int prim) {
        if (scope == Scope.HAND) return Category.HAND;
        if (scope == Scope.WORLD_WEATHER) return Category.WEATHER;
        if (prim == MetalConst.PRIM_LINE || prim == MetalConst.PRIM_LINE_STRIP
            || pipePath.equals("lines") || pipePath.startsWith("line_") || pipePath.endsWith("_lines")) {
            return Category.LINE;
        }
        if (activeFeatureType.contains("particle") || pipePath.contains("particle")) {
            return Category.PARTICLE;
        }
        if (pipePath.contains("weather")) return Category.WEATHER;
        if (pipePath.contains("beacon_beam")) return Category.BEACON_BEAM;
        if (pipePath.contains("lightning")) return Category.LIGHTNING;
        if (pipePath.contains("glint")) return Category.ARMOR_GLINT;
        if (pipePath.contains("eyes")) return Category.SPIDER_EYES;
        if (pipePath.contains("crumbling")) return Category.DAMAGED_BLOCK;
        if (activeFeatureType.contains("block")
            || pipePath.contains("end_portal") || pipePath.contains("end_gateway")
            || tex0Label.contains("chest") || tex0Label.contains("signs")
            || tex0Label.contains("beds") || tex0Label.contains("banner")
            || tex0Label.contains("shulker") || tex0Label.contains("decorated_pot")) {
            return Category.BLOCK_ENTITY;
        }
        if (activeFeatureType.contains("outline") || activeFeatureType.contains("gizmo")) {
            return Category.LINE;
        }
        if (pipePath.contains("leash") || pipePath.contains("debug")) {
            return Category.BASIC;
        }
        return Category.ENTITY;
    }

    private int resolveBlockEntityId(Category cat, String pipeName, String tex0Label) {
        if (cat != Category.BLOCK_ENTITY || activeProperties == null) return -1;
        if (pipeName.contains("end_portal") || pipeName.contains("end_gateway")) {
            return activeProperties.blockId("minecraft:end_portal", -1);
        }
        if (tex0Label.contains("chest")) {
            return activeProperties.blockId("minecraft:chest", -1);
        }
        if (tex0Label.contains("signs")) {
            return activeProperties.blockId("minecraft:oak_sign", -1);
        }
        if (tex0Label.contains("shulker")) {
            return activeProperties.blockId("minecraft:shulker_box", -1);
        }
        return -1;
    }

    private int resolveEntityId(String fqName, int fallback) {
        if (activeProperties == null) return fallback;
        int id = activeProperties.entityId(fqName, -1);
        return id >= 0 ? id : fallback;
    }

    private static int resolveRenderStage(Category cat, boolean translucent) {
        return switch (cat) {
            case HAND -> translucent ? 23 : 16; // MC_RENDER_STAGE_HAND_TRANSLUCENT / HAND_SOLID
            case ENTITY, ARMOR_GLINT, SPIDER_EYES, LIGHTNING -> 11; // MC_RENDER_STAGE_ENTITIES
            case BLOCK_ENTITY, BEACON_BEAM -> 12; // MC_RENDER_STAGE_BLOCK_ENTITIES
            case DAMAGED_BLOCK -> 13; // MC_RENDER_STAGE_DESTROY
            case LINE -> 14; // MC_RENDER_STAGE_OUTLINE
            case PARTICLE -> 19; // MC_RENDER_STAGE_PARTICLES
            case WEATHER -> 21; // MC_RENDER_STAGE_RAIN_SNOW
            case BASIC -> 15; // MC_RENDER_STAGE_DEBUG
        };
    }

    private static int resolveVertexIndex(
        boolean indexed, long ibAddr, long ibSize, int idxBytes, int idxPos, int baseVertex, int maxVertIndex
    ) {
        int raw;
        if (!indexed) {
            raw = idxPos;
        } else {
            long byteOff = (long) idxPos * idxBytes;
            if (byteOff < 0 || byteOff + idxBytes > ibSize) {
                raw = 0;
            } else if (idxBytes == 4) {
                raw = MemoryUtil.memGetInt(ibAddr + byteOff);
            } else {
                raw = Short.toUnsignedInt(MemoryUtil.memGetShort(ibAddr + byteOff));
            }
        }
        int v = raw + baseVertex;
        return Math.clamp(v, 0, maxVertIndex);
    }

    private static void writeVertex(
        float[] out,
        int poolFloatOffset,
        int vertIndex,
        long addr,
        int posOff,
        int colOff,
        int uv0Off,
        int uv2Off,
        int normOff,
        float offX, float offY, float offZ,
        float modR, float modG, float modB, float modA,
        boolean emissive,
        float fallbackNx, float fallbackNy, float fallbackNz,
        float midU, float midV,
        float tx, float ty, float tz, float handed,
        int mcEntityId
    ) {
        int o = poolFloatOffset + vertIndex * VERTEX_FLOATS;
        // loc 0: iridis_Vertex
        out[o + 0] = MemoryUtil.memGetFloat(addr + posOff) + offX;
        out[o + 1] = MemoryUtil.memGetFloat(addr + posOff + 4) + offY;
        out[o + 2] = MemoryUtil.memGetFloat(addr + posOff + 8) + offZ;
        out[o + 3] = 1.0f;

        // loc 1: iridis_Color
        if (colOff >= 0) {
            int rgba = MemoryUtil.memGetInt(addr + colOff);
            out[o + 4] = ((rgba & 0xFF) / 255.0f) * modR;
            out[o + 5] = (((rgba >>> 8) & 0xFF) / 255.0f) * modG;
            out[o + 6] = (((rgba >>> 16) & 0xFF) / 255.0f) * modB;
            out[o + 7] = (((rgba >>> 24) & 0xFF) / 255.0f) * modA;
        } else {
            out[o + 4] = modR;
            out[o + 5] = modG;
            out[o + 6] = modB;
            out[o + 7] = modA;
        }

        // loc 2: iridis_TexCoord0
        if (uv0Off >= 0) {
            out[o + 8] = MemoryUtil.memGetFloat(addr + uv0Off);
            out[o + 9] = MemoryUtil.memGetFloat(addr + uv0Off + 4);
        } else {
            out[o + 8] = 0.0f;
            out[o + 9] = 0.0f;
        }
        out[o + 10] = 0.0f;
        out[o + 11] = 1.0f;

        // loc 3: iridis_TexCoord1 (raw OptiFine/Iris [0..240] lightmap coords; gl_TextureMatrix[1] maps to [0.03125..0.96875])
        if (emissive) {
            out[o + 12] = 240.0f;
            out[o + 13] = 240.0f;
        } else if (uv2Off >= 0) {
            short lu = MemoryUtil.memGetShort(addr + uv2Off);
            short lv = MemoryUtil.memGetShort(addr + uv2Off + 2);
            out[o + 12] = Math.clamp((float) lu, 0.0f, 240.0f);
            out[o + 13] = Math.clamp((float) lv, 0.0f, 240.0f);
        } else {
            out[o + 12] = 0.0f;
            out[o + 13] = 240.0f;
        }
        out[o + 14] = 0.0f;
        out[o + 15] = 1.0f;

        // loc 4: iridis_Normal
        if (normOff >= 0) {
            float nx = MemoryUtil.memGetByte(addr + normOff) / 127.0f;
            float ny = MemoryUtil.memGetByte(addr + normOff + 1) / 127.0f;
            float nz = MemoryUtil.memGetByte(addr + normOff + 2) / 127.0f;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1e-4f) {
                out[o + 16] = nx / len;
                out[o + 17] = ny / len;
                out[o + 18] = nz / len;
            } else {
                out[o + 16] = fallbackNx;
                out[o + 17] = fallbackNy;
                out[o + 18] = fallbackNz;
            }
        } else {
            out[o + 16] = fallbackNx;
            out[o + 17] = fallbackNy;
            out[o + 18] = fallbackNz;
        }
        out[o + 19] = 0.0f;

        // loc 5: mc_Entity
        out[o + 20] = mcEntityId >= 0 ? (float) mcEntityId : 0.0f;
        out[o + 21] = 0.0f;
        out[o + 22] = 0.0f;
        out[o + 23] = 0.0f;

        // loc 6: mc_midTexCoord
        out[o + 24] = midU;
        out[o + 25] = midV;
        out[o + 26] = 0.0f;
        out[o + 27] = 1.0f;

        // loc 7: at_tangent
        out[o + 28] = tx;
        out[o + 29] = ty;
        out[o + 30] = tz;
        out[o + 31] = handed;
    }
}
