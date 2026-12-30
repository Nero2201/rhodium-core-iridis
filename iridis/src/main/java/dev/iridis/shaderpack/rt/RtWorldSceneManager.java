package dev.iridis.shaderpack.rt;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalCommandEncoder;
import dev.rhodium.backend.MetalComputePipeline;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.lwjgl.system.MemoryUtil;

/**
 * Incremental Apple Silicon Hardware Ray Tracing scene manager for Minecraft 26.4.
 *
 * <p>Each loaded {@link SectionMesh} builds its per-layer hardware BLAS ({@code MTLAccelerationStructure})
 * and compact {@code RtQuadMeta} buffer <em>once</em> on the GPU via a fast compute unpacker, then caches
 * it across frames (0 ms/frame for static chunks). Each frame builds one lightweight 360-degree
 * camera-relative TLAS around the player (including behind-camera geometry for true off-screen
 * reflections and shadows), plus a compact GPU emitter list for direct colored lighting (NEE/RIS).
 */
public final class RtWorldSceneManager implements AutoCloseable {
    public static final int RT_MASK_SOLID = 0x01;
    public static final int RT_MASK_CUTOUT = 0x02;
    public static final int RT_MASK_TRANSLUCENT = 0x04;

    private static final int MAX_TLAS_INSTANCES = 1536;
    private static final int MAX_EMITTERS = 192;
    private static final int MAX_NEW_BLAS_PER_FRAME = 24; // prevents frame hitch when flying fast
    private static final int QUAD_META_BYTES = 64;
    private static final int INSTANCE_META_BYTES = 32;
    private static final int EMITTER_BYTES = 32;

    /**
     * Per-frame hardware RT scene snapshot bound directly by {@link IridisRtRenderer}.
     * {@code tlasHandle} is deferred-released automatically after the frame's GPU work completes.
     */
    public record FrameScene(
        long tlasHandle,
        MetalBuffer instanceMetaBuf,
        long instanceMetaOffset,
        int instanceCount,
        MetalBuffer emitterBuf,
        long emitterOffset,
        int emitterCount,
        long[] residentResources,
        int cachedBlasCount,
        int newlyBuiltBlasThisFrame
    ) {
        public boolean isReady() {
            return tlasHandle != 0L && instanceCount > 0 && instanceMetaBuf != null;
        }
    }

    private record LocalEmitter(float lx, float ly, float lz, float r, float g, float b, float intensity, int blockId) {}

    private static final class CachedLayerBlas {
        final int layerMask;
        final int faceCount;
        final MetalBuffer posBuf;
        final MetalBuffer quadMetaBuf;
        final long blasHandle;
        final List<LocalEmitter> emitters;

        CachedLayerBlas(
            int layerMask, int faceCount, MetalBuffer posBuf, MetalBuffer quadMetaBuf,
            long blasHandle, List<LocalEmitter> emitters
        ) {
            this.layerMask = layerMask;
            this.faceCount = faceCount;
            this.posBuf = posBuf;
            this.quadMetaBuf = quadMetaBuf;
            this.blasHandle = blasHandle;
            this.emitters = emitters;
        }

        void destroy(MetalCommandEncoder enc) {
            if (blasHandle != 0L) {
                long h = blasHandle;
                enc.deferDestroy(() -> MetalNative.release(h));
            }
            if (posBuf != null && !posBuf.isClosed()) {
                posBuf.close();
            }
            if (quadMetaBuf != null && !quadMetaBuf.isClosed()) {
                quadMetaBuf.close();
            }
        }
    }

    private static final class CachedSection {
        final CachedLayerBlas[] layers = new CachedLayerBlas[3]; // 0=SOLID, 1=CUTOUT, 2=TRANSLUCENT
        long lastUsedFrame;

        void destroy(MetalCommandEncoder enc) {
            for (int i = 0; i < layers.length; i++) {
                if (layers[i] != null) {
                    layers[i].destroy(enc);
                    layers[i] = null;
                }
            }
        }
    }

    private static final String UNPACK_CHUNK_MSL = """
        #include <metal_stdlib>
        using namespace metal;

        struct UnpackParams {
            uint startTexel;
            uint bakedTexel;
            uint faceCount;
            uint layerFlag;
        };

        struct RtQuadMeta {
            float2 uv0;
            float2 uv1;
            float2 uv2;
            float2 uv3;
            float3 faceNormal;
            uint colorPacked;
            uint blockId;
            uint emissionAndLayer;
            uint pad0;
        };

        inline float3 unpack_mc_pos(int packed) {
            return float3(float((packed & 0xFF) - 7),
                          float(((packed >> 8) & 0xFF) - 7),
                          float(((packed >> 16) & 0xFF) - 7)) / 15.0f;
        }

        kernel void rt_unpack_chunk_mesh(
            device const uint4 *terrainData [[buffer(0)]],
            constant UnpackParams &params [[buffer(1)]],
            device packed_float3 *outPositions [[buffer(2)]],
            device RtQuadMeta *outQuads [[buffer(3)]],
            uint gid [[thread_position_in_grid]]
        ) {
            if (gid >= params.faceCount) return;

            uint faceOffset = params.startTexel + gid * 2u;
            uint4 pd1 = terrainData[faceOffset];
            uint4 pd2 = terrainData[faceOffset + 1u];

            float3 basePos = unpack_mc_pos(int(pd1.x));
            uint qBase = params.bakedTexel + pd2.y * 8u;

            float4 c0 = as_type<float4>(terrainData[qBase + 0u]);
            float v0  = as_type<float>(terrainData[qBase + 1u].x);
            float4 c1 = as_type<float4>(terrainData[qBase + 2u]);
            float v1  = as_type<float>(terrainData[qBase + 3u].x);
            float4 c2 = as_type<float4>(terrainData[qBase + 4u]);
            float v2  = as_type<float>(terrainData[qBase + 5u].x);
            float4 c3 = as_type<float4>(terrainData[qBase + 6u]);
            float v3  = as_type<float>(terrainData[qBase + 7u].x);

            float3 p0 = basePos + c0.xyz;
            float3 p1 = basePos + c1.xyz;
            float3 p2 = basePos + c2.xyz;
            float3 p3 = basePos + c3.xyz;

            uint vBase = gid * 4u;
            outPositions[vBase + 0u] = p0;
            outPositions[vBase + 1u] = p1;
            outPositions[vBase + 2u] = p2;
            outPositions[vBase + 3u] = p3;

            float3 e1 = c1.xyz - c0.xyz;
            float3 e2 = c2.xyz - c0.xyz;
            float3 n = cross(e1, e2);
            float nLen = length(n);
            n = (nLen > 1e-6f) ? (n / nLen) : float3(0.0f, 1.0f, 0.0f);

            RtQuadMeta q;
            q.uv0 = float2(c0.w, v0);
            q.uv1 = float2(c1.w, v1);
            q.uv2 = float2(c2.w, v2);
            q.uv3 = float2(c3.w, v3);
            q.faceNormal = n;
            q.colorPacked = pd1.y;
            q.blockId = pd2.z;
            q.emissionAndLayer = (pd2.w & 0xFFFFu) | (params.layerFlag << 16u);
            q.pad0 = 0u;
            outQuads[gid] = q;
        }
        """;

    private static final ChunkSectionLayer[] RT_LAYERS = new ChunkSectionLayer[] {
        ChunkSectionLayer.SOLID,
        ChunkSectionLayer.CUTOUT,
        ChunkSectionLayer.TRANSLUCENT
    };

    private final MetalDevice device;
    private final MetalComputePipeline unpackPso;
    private final IdentityHashMap<SectionMesh, CachedSection> cache = new IdentityHashMap<>();
    private MetalBuffer sharedQuadIndexBuf;
    private int sharedQuadIndexCapacityFaces = 0;
    private long frameSerial = 0L;

    // Reusable per-frame TLAS & emitter staging arrays (zero GC churn)
    private final long[] tlasBlasHandles = new long[MAX_TLAS_INSTANCES];
    private final float[] tlasTransforms12 = new float[MAX_TLAS_INSTANCES * 12];
    private final int[] tlasMasks = new int[MAX_TLAS_INSTANCES];
    private final int[] tlasUserIds = new int[MAX_TLAS_INSTANCES];
    private final long[] instQuadMetaAddrs = new long[MAX_TLAS_INSTANCES];
    private final float[] instOriginsRel = new float[MAX_TLAS_INSTANCES * 3];
    private final int[] instLayerFlags = new int[MAX_TLAS_INSTANCES];
    private final long[] residentScratch = new long[MAX_TLAS_INSTANCES * 2];

    private final float[] emitterData = new float[MAX_EMITTERS * 8];
    private final float[] emitterDistSq = new float[MAX_EMITTERS];
    private final float[] tmpRgbi = new float[4];

    public RtWorldSceneManager(MetalDevice device) {
        this.device = device;
        this.unpackPso = MetalComputePipeline.compileMsl(
            device, "iridis_rt_unpack_chunk", UNPACK_CHUNK_MSL, "rt_unpack_chunk_mesh",
            MetalConst.MATH_FAST, 64, 1, 1
        );
        ensureSharedQuadIndexBuffer(16384);
    }

    private void ensureSharedQuadIndexBuffer(int neededFaces) {
        if (sharedQuadIndexBuf != null && !sharedQuadIndexBuf.isClosed() && neededFaces <= sharedQuadIndexCapacityFaces) {
            return;
        }
        int cap = Math.max(16384, sharedQuadIndexCapacityFaces * 2);
        while (cap < neededFaces) cap *= 2;
        if (sharedQuadIndexBuf != null && !sharedQuadIndexBuf.isClosed()) {
            sharedQuadIndexBuf.close();
        }
        long byteLen = (long) cap * 6L * 4L;
        MetalBuffer ib = (MetalBuffer) device.createBuffer(
            () -> "iridis_rt_quad_ib", GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_MAP_WRITE, byteLen
        );
        long addr = ib.contentsAddress();
        for (int f = 0; f < cap; f++) {
            int v = f * 4;
            long off = addr + (long) f * 24L;
            MemoryUtil.memPutInt(off,      v);
            MemoryUtil.memPutInt(off + 4L, v + 1);
            MemoryUtil.memPutInt(off + 8L, v + 2);
            MemoryUtil.memPutInt(off + 12L, v);
            MemoryUtil.memPutInt(off + 16L, v + 2);
            MemoryUtil.memPutInt(off + 20L, v + 3);
        }
        this.sharedQuadIndexBuf = ib;
        this.sharedQuadIndexCapacityFaces = cap;
    }

    /**
     * Updates cached per-section BLASes around {@code (camX, camY, camZ)} and constructs the current
     * frame's 360-degree camera-relative TLAS + colored emissive area-light buffer.
     */
    public FrameScene buildFrameScene(
        ViewArea viewArea,
        SectionRenderDispatcher dispatcher,
        double camX, double camY, double camZ,
        int maxRadiusChunks,
        int heldLightLevel,
        int heldItemId
    ) {
        if (!device.supportsRaytracing() || viewArea == null || dispatcher == null) {
            return null;
        }
        frameSerial++;
        MetalCommandEncoder enc = device.encoder();

        RotatingSectionStorage<SectionRenderDispatcher.RenderSection> sections = viewArea.getSections();
        if (sections == null) return null;
        int radius = Math.clamp(maxRadiusChunks, 2, 10);
        float maxDistSq = (radius * 16.0f + 16.0f) * (radius * 16.0f + 16.0f);
        int blockSize = BindGroupLayouts.TERRAIN_VERTEX_TEXEL_FORMAT.blockSize();

        SectionPos center = SectionPos.of(BlockPos.containing(camX, camY, camZ));
        int minSy = Math.max(sections.minY(), center.y() - 5);
        int maxSy = Math.min(sections.maxY(), center.y() + 5);

        int instanceCount = 0;
        int residentCount = 0;
        int emitterCount = 0;
        int newlyBuilt = 0;

        // Add player's dynamic held light (torch/lantern/sea lantern/soul lantern/glowstone) first!
        if (heldLightLevel > 0) {
            int emitMat = mapHeldItemToEmitterMat(heldItemId);
            RtMaterialTable.resolveEmitterColor(emitMat, heldLightLevel, tmpRgbi);
            emitterCount = insertEmitter(
                emitterCount,
                0.0f, -0.25f, 0.0f,
                tmpRgbi[0], tmpRgbi[1], tmpRgbi[2], tmpRgbi[3] * 1.15f,
                0.05f
            );
        }

        dispatcher.lock();
        try {
            int cx = center.x();
            int cz = center.z();
            for (int sx = cx - radius; sx <= cx + radius; sx++) {
                float dxCol = (float) ((sx << 4) + 8.0 - camX);
                float dxSq = dxCol * dxCol;
                if (dxSq > maxDistSq) continue;
                for (int sz = cz - radius; sz <= cz + radius; sz++) {
                    float dzCol = (float) ((sz << 4) + 8.0 - camZ);
                    float horizSq = dxSq + dzCol * dzCol;
                    if (horizSq > maxDistSq) continue;
                    for (int sy = minSy; sy <= maxSy; sy++) {
                        if (instanceCount >= MAX_TLAS_INSTANCES - 3) break;
                        SectionRenderDispatcher.RenderSection section = sections.getValue(sx, sy, sz);
                        if (section == null) continue;
                        SectionMesh mesh = section.getSectionMesh();
                        if (mesh == null || !mesh.hasRenderableLayers()) continue;

                        BlockPos origin = section.getRenderOrigin();
                        float relX = (float) (origin.getX() - camX);
                        float relY = (float) (origin.getY() - camY);
                        float relZ = (float) (origin.getZ() - camZ);

                        CachedSection cs = cache.get(mesh);
                        if (cs == null) {
                            if (newlyBuilt >= MAX_NEW_BLAS_PER_FRAME) {
                                continue; // Amortize initial world load over a few frames for smooth FPS
                            }
                            cs = new CachedSection();
                            for (int li = 0; li < RT_LAYERS.length; li++) {
                                ChunkSectionLayer layer = RT_LAYERS[li];
                                SectionMesh.SectionDraw draw = mesh.getSectionDraw(layer);
                                if (draw == null || draw.indexCount() <= 0) continue;
                                SectionRenderDispatcher.RenderSectionBufferSlice slice =
                                    dispatcher.getRenderSectionSlice(mesh, layer);
                                if (slice == null || !(slice.vertexBuffer() instanceof MetalBuffer vb)) continue;
                                int faceCount = (int) Long.divideUnsigned(draw.indexCount(), 6L);
                                if (faceCount <= 0) continue;

                                long vbOff = slice.vertexBufferOffset();
                                long bakedOff = vbOff + (long) faceCount * (long) layer.vertexBufferFaceSize();
                                int startTexel = (int) Long.divideUnsigned(vbOff, blockSize);
                                int bakedTexel = (int) Long.divideUnsigned(bakedOff, blockSize);

                                CachedLayerBlas clb = buildLayerBlas(enc, vb, vbOff, startTexel, bakedTexel, faceCount, li);
                                if (clb != null) {
                                    cs.layers[li] = clb;
                                    newlyBuilt++;
                                }
                            }
                            cache.put(mesh, cs);
                        }
                        cs.lastUsedFrame = frameSerial;

                        for (int li = 0; li < cs.layers.length; li++) {
                            CachedLayerBlas clb = cs.layers[li];
                            if (clb == null || instanceCount >= MAX_TLAS_INSTANCES) continue;

                            int idx = instanceCount++;
                            tlasBlasHandles[idx] = clb.blasHandle;
                            tlasMasks[idx] = clb.layerMask;
                            tlasUserIds[idx] = idx;

                            int tOff = idx * 12;
                            tlasTransforms12[tOff]      = 1.0f; tlasTransforms12[tOff + 1]  = 0.0f; tlasTransforms12[tOff + 2]  = 0.0f;
                            tlasTransforms12[tOff + 3]  = 0.0f; tlasTransforms12[tOff + 4]  = 1.0f; tlasTransforms12[tOff + 5]  = 0.0f;
                            tlasTransforms12[tOff + 6]  = 0.0f; tlasTransforms12[tOff + 7]  = 0.0f; tlasTransforms12[tOff + 8]  = 1.0f;
                            tlasTransforms12[tOff + 9]  = relX; tlasTransforms12[tOff + 10] = relY; tlasTransforms12[tOff + 11] = relZ;

                            instQuadMetaAddrs[idx] = clb.quadMetaBuf.gpuAddress();
                            int oOff = idx * 3;
                            instOriginsRel[oOff]     = relX;
                            instOriginsRel[oOff + 1] = relY;
                            instOriginsRel[oOff + 2] = relZ;
                            instLayerFlags[idx] = li;

                            residentScratch[residentCount++] = clb.blasHandle;
                            residentScratch[residentCount++] = clb.quadMetaBuf.handle();

                            // Collect nearest emitters from this section layer
                            List<LocalEmitter> lems = clb.emitters;
                            for (int ei = 0, en = lems.size(); ei < en; ei++) {
                                LocalEmitter em = lems.get(ei);
                                float ex = relX + em.lx;
                                float ey = relY + em.ly;
                                float ez = relZ + em.lz;
                                float dSq = ex * ex + ey * ey + ez * ez;
                                if (dSq > 64.0f * 64.0f) continue;
                                emitterCount = insertEmitter(
                                    emitterCount, ex, ey, ez, em.r, em.g, em.b, em.intensity, dSq
                                );
                            }
                        }
                    }
                }
            }
        } finally {
            dispatcher.unlock();
        }

        // Evict stale SectionMesh BLASes that haven't been seen in 120 frames
        if ((frameSerial & 31L) == 0L) {
            Iterator<Map.Entry<SectionMesh, CachedSection>> it = cache.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<SectionMesh, CachedSection> e = it.next();
                if (frameSerial - e.getValue().lastUsedFrame > 120L) {
                    e.getValue().destroy(enc);
                    it.remove();
                }
            }
        }

        if (instanceCount <= 0) {
            return null;
        }

        // Build per-frame 360-degree TLAS on hardware RT cores
        long tlasHandle = enc.buildTlas(tlasBlasHandles, tlasTransforms12, tlasMasks, tlasUserIds, instanceCount);
        if (tlasHandle == 0L) {
            return null;
        }
        // Automatically release transient TLAS once this frame's GPU submission completes
        enc.deferDestroy(() -> MetalNative.release(tlasHandle));

        // Upload RtInstanceMeta[instanceCount] (32 bytes each: u64 quadMetaAddr, f32 ox, f32 oy, f32 oz, u32 layer, u32 pad)
        GpuBufferSlice.MappedView instView = enc.transientMemory().allocateGpuMapped(
            (long) instanceCount * INSTANCE_META_BYTES, 16L, GpuBuffer.USAGE_UNIFORM
        );
        ByteBuffer ibb = instView.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < instanceCount; i++) {
            int base = i * INSTANCE_META_BYTES;
            ibb.putLong(base, instQuadMetaAddrs[i]);
            ibb.putFloat(base + 8, instOriginsRel[i * 3]);
            ibb.putFloat(base + 12, instOriginsRel[i * 3 + 1]);
            ibb.putFloat(base + 16, instOriginsRel[i * 3 + 2]);
            ibb.putInt(base + 20, instLayerFlags[i]);
            ibb.putInt(base + 24, 0);
            ibb.putInt(base + 28, 0);
        }

        // Upload RtEmitter[max(1, emitterCount)] (32 bytes each: float4 posAndRadius, float4 colorAndIntensity)
        int allocEmitters = Math.max(1, emitterCount);
        GpuBufferSlice.MappedView emitView = enc.transientMemory().allocateGpuMapped(
            (long) allocEmitters * EMITTER_BYTES, 16L, GpuBuffer.USAGE_UNIFORM
        );
        ByteBuffer ebb = emitView.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if (emitterCount == 0) {
            for (int k = 0; k < 8; k++) ebb.putFloat(k * 4, 0.0f);
        } else {
            for (int i = 0; i < emitterCount; i++) {
                int base = i * EMITTER_BYTES;
                int src = i * 8;
                ebb.putFloat(base,      emitterData[src]);
                ebb.putFloat(base + 4,  emitterData[src + 1]);
                ebb.putFloat(base + 8,  emitterData[src + 2]);
                ebb.putFloat(base + 12, emitterData[src + 3]);
                ebb.putFloat(base + 16, emitterData[src + 4]);
                ebb.putFloat(base + 20, emitterData[src + 5]);
                ebb.putFloat(base + 24, emitterData[src + 6]);
                ebb.putFloat(base + 28, emitterData[src + 7]);
            }
        }

        long[] residents = device.isMetal4Active() ? null : Arrays.copyOf(residentScratch, residentCount);
        return new FrameScene(
            tlasHandle,
            (MetalBuffer) instView.slice().buffer(), instView.slice().offset(), instanceCount,
            (MetalBuffer) emitView.slice().buffer(), emitView.slice().offset(), emitterCount,
            residents,
            cache.size(),
            newlyBuilt
        );
    }

    private CachedLayerBlas buildLayerBlas(
        MetalCommandEncoder enc,
        MetalBuffer terrainVb,
        long vbOff,
        int startTexel,
        int bakedTexel,
        int faceCount,
        int layerIndex
    ) {
        ensureSharedQuadIndexBuffer(faceCount);

        long posBytes = (long) faceCount * 4L * 12L;
        long metaBytes = (long) faceCount * (long) QUAD_META_BYTES;
        MetalBuffer posBuf = (MetalBuffer) device.createBuffer(() -> "iridis_rt_pos", GpuBuffer.USAGE_VERTEX, posBytes);
        MetalBuffer metaBuf = (MetalBuffer) device.createBuffer(() -> "iridis_rt_qmeta", GpuBuffer.USAGE_UNIFORM, metaBytes);

        GpuBufferSlice.MappedView paramView = enc.transientMemory().allocateGpuMapped(16L, 16L, GpuBuffer.USAGE_UNIFORM);
        ByteBuffer pbb = paramView.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        pbb.putInt(0, startTexel);
        pbb.putInt(4, bakedTexel);
        pbb.putInt(8, faceCount);
        pbb.putInt(12, layerIndex);

        // GPU compute unpack: MC 26.4 32B packed faces -> float3 positions + 64B RtQuadMeta
        enc.dispatchCompute(
            unpackPso,
            (faceCount + 63) / 64, 1, 1,
            new long[] {
                terrainVb.handle(),
                ((MetalBuffer) paramView.slice().buffer()).handle(),
                posBuf.handle(),
                metaBuf.handle()
            },
            new long[] {
                0L,
                paramView.slice().offset(),
                0L,
                0L
            },
            null,
            null
        );

        boolean opaque = (layerIndex == 0);
        int mask = (layerIndex == 0) ? RT_MASK_SOLID : ((layerIndex == 1) ? RT_MASK_CUTOUT : RT_MASK_TRANSLUCENT);
        long blas = enc.buildBlas(
            posBuf, 0L, 12, MetalConst.RT_FMT_FLOAT3,
            sharedQuadIndexBuf, 0L, MetalConst.INDEX_UINT32,
            faceCount * 2, opaque
        );
        if (blas == 0L) {
            posBuf.close();
            metaBuf.close();
            return null;
        }

        // Fast one-time CPU UMA scan over the 32B face headers to extract deduplicated colored emitters!
        List<LocalEmitter> emitters = extractLocalEmitters(enc, terrainVb, vbOff, faceCount);
        return new CachedLayerBlas(mask, faceCount, posBuf, metaBuf, blas, emitters);
    }

    private List<LocalEmitter> extractLocalEmitters(
        MetalCommandEncoder enc, MetalBuffer terrainVb, long vbOff, int faceCount
    ) {
        long neededBytes = (long) faceCount * 32L;
        long baseAddr = terrainVb.resolveReadableAddress(enc.currentSubmitIndex(), vbOff, neededBytes);
        if (baseAddr == 0L) return List.of();
        long span = terrainVb.resolveReadableSpan(enc.currentSubmitIndex(), vbOff, neededBytes);
        if (span < neededBytes) return List.of();

        // Deduplicate by quantized integer block coordinate inside [0..15]^3 using a compact bitset (4096 bits = 64 longs)
        long[] seenBits = null;
        List<LocalEmitter> out = null;
        for (int f = 0; f < faceCount; f++) {
            long ptr = baseAddr + (long) f * 32L;
            int blockId = MemoryUtil.memGetInt(ptr + 24L);
            int emitAndFlags = MemoryUtil.memGetInt(ptr + 28L);
            int emission = emitAndFlags & 0xF;
            if (emission < 3 && !RtMaterialTable.isEmitterId(blockId)) continue;

            int packedPos = MemoryUtil.memGetInt(ptr);
            float bx = ((packedPos & 0xFF) - 7) / 15.0f;
            float by = (((packedPos >> 8) & 0xFF) - 7) / 15.0f;
            float bz = (((packedPos >> 16) & 0xFF) - 7) / 15.0f;
            int ix = Math.clamp((int) Math.floor(bx + 0.5f), 0, 15);
            int iy = Math.clamp((int) Math.floor(by + 0.5f), 0, 15);
            int iz = Math.clamp((int) Math.floor(bz + 0.5f), 0, 15);
            int cellIdx = (iy << 8) | (iz << 4) | ix;

            if (seenBits == null) {
                seenBits = new long[64];
                out = new ArrayList<>(4);
            }
            long bit = 1L << (cellIdx & 63);
            if ((seenBits[cellIdx >>> 6] & bit) != 0L) continue;
            seenBits[cellIdx >>> 6] |= bit;

            RtMaterialTable.resolveEmitterColor(blockId, emission, tmpRgbi);
            out.add(new LocalEmitter(ix + 0.5f, iy + 0.5f, iz + 0.5f, tmpRgbi[0], tmpRgbi[1], tmpRgbi[2], tmpRgbi[3], blockId));
            if (out.size() >= 32) break; // cap per section (e.g. giant lava lake) so 1 lake doesn't starve nearby torches
        }
        return out != null ? out : List.of();
    }

    private int insertEmitter(
        int count, float x, float y, float z, float r, float g, float b, float intensity, float distSq
    ) {
        int slot;
        if (count < MAX_EMITTERS) {
            slot = count++;
        } else {
            // Replace farthest emitter if this one is closer
            int farthestIdx = -1;
            float farthestD = distSq;
            for (int i = 0; i < MAX_EMITTERS; i++) {
                if (emitterDistSq[i] > farthestD) {
                    farthestD = emitterDistSq[i];
                    farthestIdx = i;
                }
            }
            if (farthestIdx < 0) return count;
            slot = farthestIdx;
        }
        emitterDistSq[slot] = distSq;
        int off = slot * 8;
        emitterData[off]     = x;
        emitterData[off + 1] = y;
        emitterData[off + 2] = z;
        emitterData[off + 3] = 0.45f; // emitter area radius (blocks)
        emitterData[off + 4] = r;
        emitterData[off + 5] = g;
        emitterData[off + 6] = b;
        emitterData[off + 7] = intensity;
        return count;
    }

    private static int mapHeldItemToEmitterMat(int heldItemId) {
        if (RtMaterialTable.isEmitterId(heldItemId)) return heldItemId;
        return RtMaterialTable.MAT_EMIT_TORCH;
    }

    @Override
    public void close() {
        MetalCommandEncoder enc = device.encoder();
        for (CachedSection cs : cache.values()) {
            cs.destroy(enc);
        }
        cache.clear();
        if (sharedQuadIndexBuf != null && !sharedQuadIndexBuf.isClosed()) {
            sharedQuadIndexBuf.close();
            sharedQuadIndexBuf = null;
        }
        if (unpackPso != null && !unpackPso.isClosed()) {
            unpackPso.close();
        }
    }
}
