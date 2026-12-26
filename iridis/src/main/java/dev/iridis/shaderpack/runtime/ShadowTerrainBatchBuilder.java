package dev.iridis.shaderpack.runtime;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalCommandEncoder;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.nativebridge.MetalConst;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * Builds shadow-range GPU-indirect terrain batches from Minecraft 26.4's loaded {@link ViewArea}
 * sections using exact 3D shadow-frustum caster culling: keeps every section (including trees and
 * hills behind the player) whose shadow ray intersects the player's visible camera frustum, while
 * aggressively culling off-axis, behind-frustum, and beyond-shadow-distance sections before GPU
 * submission.
 */
public final class ShadowTerrainBatchBuilder {
    // 16^3 section circumradius is 8*sqrt(3) = 13.86m; +1.64m waving foliage/jitter allowance = 15.5m.
    private static final float SECTION_MARGIN = 15.5f;

    public record Result(
        MetalBuffer infosBuf,
        long infosOffset,
        List<TerrainDrawFrame.Batch> solid,
        List<TerrainDrawFrame.Batch> cutout,
        List<TerrainDrawFrame.Batch> translucent,
        int shadowSectionCount
    ) {}

    private static final class DrawBucket {
        MetalBuffer vb;
        MetalBuffer customIb;
        IndexType customIdxType;
        int[] drawInts = new int[5 * 64];
        int drawCount = 0;

        void reset(MetalBuffer vb, MetalBuffer customIb, IndexType customIdxType) {
            this.vb = vb;
            this.customIb = customIb;
            this.customIdxType = customIdxType;
            this.drawCount = 0;
        }

        void add(int indexCount, int firstIndex, int baseInstance) {
            int pos = drawCount * 5;
            if (pos + 5 > drawInts.length) {
                drawInts = Arrays.copyOf(drawInts, drawInts.length * 2);
            }
            drawInts[pos] = indexCount;
            drawInts[pos + 1] = 1;
            drawInts[pos + 2] = firstIndex;
            drawInts[pos + 3] = 0;
            drawInts[pos + 4] = baseInstance;
            drawCount++;
        }
    }

    private static final ChunkSectionLayer[] ALL_LAYERS = ChunkSectionLayer.values();
    @SuppressWarnings("unchecked")
    private final ArrayList<DrawBucket>[] reusableLayerBuckets = new ArrayList[ALL_LAYERS.length];
    private final int[] activeBucketCounts = new int[ALL_LAYERS.length];
    private int[] infosScratch = new int[6 * 2048];

    {
        for (int i = 0; i < ALL_LAYERS.length; i++) {
            reusableLayerBuckets[i] = new ArrayList<>(4);
        }
    }
    private final Matrix4f scratchShadowFromView = new Matrix4f();
    private final Vector4f scratchNear = new Vector4f();
    private final Vector4f scratchFar = new Vector4f();
    private final Vector4f scratchShadow = new Vector4f();
    private final float[] scratchBounds = new float[6];

    /**
     * Projects the player's camera frustum (clamped to {@code shadowDist}) into shadow view space
     * to compute a conservative caster volume {@code [minX, maxX, minY, maxY, minZ, maxZ]}.
     *
     * <p>In shadow view space, {@code +Z} points toward the sun/moon and light rays travel along
     * {@code -Z}. Therefore any caster strictly outside {@code [minX, maxX] x [minY, maxY]} or
     * strictly below {@code minZ} (farther from the light than every visible point in the camera
     * frustum) can never cast a visible shadow onto the screen, while casters with {@code z > maxZ}
     * (between the light and the camera, including behind-the-player trees) are always preserved.
     */
    public static boolean computeShadowFrustumBounds(
        FrameUniforms u,
        float shadowDist,
        Matrix4f tmpShadowFromView,
        Vector4f tmpNear,
        Vector4f tmpFar,
        Vector4f tmpShadow,
        float[] outBounds
    ) {
        return computeShadowFrustumBounds(
            u, shadowDist, -400.0f, 400.0f,
            tmpShadowFromView, tmpNear, tmpFar, tmpShadow, outBounds
        );
    }

    public static boolean computeShadowFrustumBounds(
        FrameUniforms u,
        float shadowDist,
        float minWorldRelY,
        float maxWorldRelY,
        Matrix4f tmpShadowFromView,
        Vector4f tmpNear,
        Vector4f tmpFar,
        Vector4f tmpShadow,
        float[] outBounds
    ) {
        float halfBound = Math.max(16.0f, shadowDist) + SECTION_MARGIN;
        if (u == null || Math.abs(u.projection.determinant()) < 1e-8f || Math.abs(u.modelView.determinant()) < 1e-8f) {
            outBounds[0] = -halfBound;
            outBounds[1] = halfBound;
            outBounds[2] = -halfBound;
            outBounds[3] = halfBound;
            outBounds[4] = -360.0f;
            outBounds[5] = 140.0f;
            return false;
        }

        float minX = Float.POSITIVE_INFINITY, maxX = Float.NEGATIVE_INFINITY;
        float minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        float minZ = Float.POSITIVE_INFINITY;

        // Always include camera origin so immediate player/surroundings are never clipped.
        tmpShadow.set(0.0f, 0.0f, 0.0f, 1.0f).mul(u.shadowModelView);
        minX = maxX = tmpShadow.x;
        minY = maxY = tmpShadow.y;
        minZ = tmpShadow.z;

        float maxRayLen = Math.max(24.0f, shadowDist + 16.0f);
        for (int ix = -1; ix <= 1; ix += 2) {
            for (int iy = -1; iy <= 1; iy += 2) {
                tmpNear.set(ix, iy, -1.0f, 1.0f).mul(u.projectionInverse);
                if (Math.abs(tmpNear.w) < 1e-6f) continue;
                tmpNear.div(tmpNear.w);

                tmpFar.set(ix, iy, 1.0f, 1.0f).mul(u.projectionInverse);
                if (Math.abs(tmpFar.w) < 1e-6f) continue;
                tmpFar.div(tmpFar.w);

                float dx = tmpFar.x - tmpNear.x;
                float dy = tmpFar.y - tmpNear.y;
                float dz = tmpFar.z - tmpNear.z;
                float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len > maxRayLen && len > 1e-4f) {
                    float t = maxRayLen / len;
                    tmpFar.set(tmpNear.x + dx * t, tmpNear.y + dy * t, tmpNear.z + dz * t, 1.0f);
                }

                // Transform into camera-relative world space and clamp Y to loaded world slab so
                // looking downward never pulls the shadow frustum deep below bedrock.
                tmpNear.mul(u.modelViewInverse);
                tmpFar.mul(u.modelViewInverse);
                if (tmpFar.y < minWorldRelY) tmpFar.y = minWorldRelY;
                else if (tmpFar.y > maxWorldRelY) tmpFar.y = maxWorldRelY;

                tmpShadow.set(tmpNear.x, tmpNear.y, tmpNear.z, 1.0f).mul(u.shadowModelView);
                if (tmpShadow.x < minX) minX = tmpShadow.x;
                if (tmpShadow.x > maxX) maxX = tmpShadow.x;
                if (tmpShadow.y < minY) minY = tmpShadow.y;
                if (tmpShadow.y > maxY) maxY = tmpShadow.y;
                if (tmpShadow.z < minZ) minZ = tmpShadow.z;

                tmpShadow.set(tmpFar.x, tmpFar.y, tmpFar.z, 1.0f).mul(u.shadowModelView);
                if (tmpShadow.x < minX) minX = tmpShadow.x;
                if (tmpShadow.x > maxX) maxX = tmpShadow.x;
                if (tmpShadow.y < minY) minY = tmpShadow.y;
                if (tmpShadow.y > maxY) maxY = tmpShadow.y;
                if (tmpShadow.z < minZ) minZ = tmpShadow.z;
            }
        }

        outBounds[0] = Math.max(-halfBound, minX - SECTION_MARGIN);
        outBounds[1] = Math.min(halfBound, maxX + SECTION_MARGIN);
        outBounds[2] = Math.max(-halfBound, minY - SECTION_MARGIN);
        outBounds[3] = Math.min(halfBound, maxY + SECTION_MARGIN);
        outBounds[4] = Math.max(-360.0f, minZ - SECTION_MARGIN);
        outBounds[5] = 140.0f;
        return true;
    }

    public Result build(
        MetalDevice dev,
        ShaderPackPipeline pipeline,
        ClientLevel level,
        ViewArea viewArea,
        SectionRenderDispatcher dispatcher,
        CameraRenderState camera,
        OptionsRenderState options,
        RenderSystem.AutoStorageIndexBuffer seqBuf,
        int visibleMaxIndices
    ) {
        if (dev == null || pipeline == null || viewArea == null || dispatcher == null
            || camera == null || camera.pos == null) {
            return null;
        }
        RotatingSectionStorage<SectionRenderDispatcher.RenderSection> sections = viewArea.getSections();
        if (sections == null) return null;
        SectionPos center = sections.centerSectionPos();
        if (center == null) return null;

        float rawShadowDist = Math.max(16.0f, pipeline.shadowDistance());
        float distMul = pipeline.shadowDistanceRenderMul();
        float shadowDist = (distMul > 0.0f && distMul < 1.0f) ? Math.max(16.0f, rawShadowDist * distMul) : rawShadowDist;
        int radiusChunks = Math.min(sections.radius(), (int) Math.ceil((shadowDist + 20.0f) / 16.0f));
        int minSy = sections.minY();
        int maxSy = sections.maxY();
        float maxHorizDistSq = (shadowDist + 20.0f) * (shadowDist + 20.0f);

        Vec3 camPos = camera.pos;
        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        float minWorldRelY = (float) ((minSy << 4) - camY);
        float maxWorldRelY = (float) (((maxSy + 1) << 4) - camY);

        computeShadowFrustumBounds(
            pipeline.uniforms(), shadowDist, minWorldRelY, maxWorldRelY,
            scratchShadowFromView, scratchNear, scratchFar, scratchShadow, scratchBounds
        );
        float cullMinX = scratchBounds[0];
        float cullMaxX = scratchBounds[1];
        float cullMinY = scratchBounds[2];
        float cullMaxY = scratchBounds[3];
        float cullMinZ = scratchBounds[4];
        float cullMaxZ = scratchBounds[5];

        LayerLightEventListener skyLight = (level != null && level.dimensionType().hasSkyLight())
            ? level.getLightEngine().getLayerListener(LightLayer.SKY)
            : null;
        Matrix4f smv = pipeline.uniforms().shadowModelView;
        float m00 = smv.m00(), m10 = smv.m10(), m20 = smv.m20(), m30 = smv.m30();
        float m01 = smv.m01(), m11 = smv.m11(), m21 = smv.m21(), m31 = smv.m31();
        float m02 = smv.m02(), m12 = smv.m12(), m22 = smv.m22(), m32 = smv.m32();

        Arrays.fill(activeBucketCounts, 0);
        ChunkSectionLayer[] layers = ALL_LAYERS;

        int infoCount = 0;
        int shadowSectionsIncluded = 0;
        int maxShadowSeqIndices = visibleMaxIndices;
        int blockSize = BindGroupLayouts.TERRAIN_VERTEX_TEXEL_FORMAT.blockSize();
        long fadeMs = options != null ? Util.toMillis(options.chunkSectionFadeInTime) : 0L;
        long nowMs = Util.getMillis();

        dispatcher.lock();
        try {
            int cx = center.x();
            int cz = center.z();
            for (int sx = cx - radiusChunks; sx <= cx + radiusChunks; sx++) {
                float colRx = (float) ((sx << 4) + 8.0 - camX);
                float colRxSq = colRx * colRx;
                if (colRxSq > maxHorizDistSq) continue;
                for (int sz = cz - radiusChunks; sz <= cz + radiusChunks; sz++) {
                    float colRz = (float) ((sz << 4) + 8.0 - camZ);
                    if (colRxSq + colRz * colRz > maxHorizDistSq) continue;
                    // Iterate TOP-DOWN per column so we mirror Minecraft's SkyLightSectionStorage
                    // inheritance exactly: deep underground cave sections return dl == null and
                    // inherit sky-light 0 from the nearest non-null DataLayer above them.
                    boolean lastNonNullSkyEmpty = false;
                    boolean prevSectionSkyEmpty = false;
                    for (int sy = maxSy; sy >= minSy; sy--) {
                        boolean currSkyEmpty = lastNonNullSkyEmpty;
                        if (skyLight != null) {
                            DataLayer dl = skyLight.getDataLayerData(SectionPos.of(sx, sy, sz));
                            if (dl != null) {
                                currSkyEmpty = isSkyLayerAllZero(dl);
                                lastNonNullSkyEmpty = currSkyEmpty;
                            }
                        }
                        boolean aboveSkyEmpty = prevSectionSkyEmpty;
                        prevSectionSkyEmpty = currSkyEmpty;

                        // Buried underground cave culling: if both this section and the 16m section
                        // directly above it have zero sky light across all 4096 blocks and lie below
                        // the player, sunlight cannot reach or cast shadows from it.
                        if (skyLight != null && currSkyEmpty && aboveSkyEmpty && ((sy << 4) + 16) < camY - 8.0) {
                            continue;
                        }

                        SectionRenderDispatcher.RenderSection section = sections.getValue(sx, sy, sz);
                        if (section == null) continue;
                        SectionMesh mesh = section.getSectionMesh();
                        if (mesh == null || !mesh.hasRenderableLayers()) continue;

                        BlockPos origin = section.getRenderOrigin();
                        float rx = (float) (origin.getX() + 8.0 - camX);
                        float ry = (float) (origin.getY() + 8.0 - camY);
                        float rz = (float) (origin.getZ() + 8.0 - camZ);
                        float svx = m00 * rx + m10 * ry + m20 * rz + m30;
                        if (svx < cullMinX || svx > cullMaxX) continue;
                        float svy = m01 * rx + m11 * ry + m21 * rz + m31;
                        if (svy < cullMinY || svy > cullMaxY) continue;
                        float svz = m02 * rx + m12 * ry + m22 * rz + m32;
                        if (svz < cullMinZ || svz > cullMaxZ) continue;

                        int ox = origin.getX();
                        int oy = origin.getY();
                        int oz = origin.getZ();
                        shadowSectionsIncluded++;
                        int visBits = Float.floatToRawIntBits(section.getVisibility(nowMs, fadeMs));

                        for (ChunkSectionLayer layer : layers) {
                            SectionMesh.SectionDraw draw = mesh.getSectionDraw(layer);
                            if (draw == null || draw.indexCount() <= 0) continue;
                            SectionRenderDispatcher.RenderSectionBufferSlice slice =
                                dispatcher.getRenderSectionSlice(mesh, layer);
                            if (slice == null || !(slice.vertexBuffer() instanceof MetalBuffer vb)) continue;

                            MetalBuffer customIb = null;
                            IndexType customIdxType = null;
                            int firstIndex = 0;
                            if (draw.hasCustomIndexBuffer()) {
                                if (!(slice.indexBuffer() instanceof MetalBuffer cib)) continue;
                                customIb = cib;
                                customIdxType = draw.indexType();
                                firstIndex = (int) (slice.indexBufferOffset() / customIdxType.bytes);
                            } else if (draw.indexCount() > maxShadowSeqIndices) {
                                maxShadowSeqIndices = draw.indexCount();
                            }

                            long faceCount = Long.divideUnsigned(draw.indexCount(), 6L);
                            long vbOff = slice.vertexBufferOffset();
                            long bakedOff = vbOff + faceCount * (long) layer.vertexBufferFaceSize();
                            int startTexel = (int) Long.divideUnsigned(vbOff, blockSize);
                            int bakedTexel = (int) Long.divideUnsigned(bakedOff, blockSize);

                            int baseInstance = infoCount++;
                            int iPos = baseInstance * 6;
                            if (iPos + 6 > infosScratch.length) {
                                infosScratch = Arrays.copyOf(infosScratch, infosScratch.length * 2);
                            }
                            infosScratch[iPos] = ox;
                            infosScratch[iPos + 1] = oy;
                            infosScratch[iPos + 2] = oz;
                            infosScratch[iPos + 3] = visBits;
                            infosScratch[iPos + 4] = startTexel;
                            infosScratch[iPos + 5] = bakedTexel;

                            int li = layer.ordinal();
                            ArrayList<DrawBucket> list = reusableLayerBuckets[li];
                            int bCount = activeBucketCounts[li];
                            DrawBucket bucket = null;
                            for (int bi = 0; bi < bCount; bi++) {
                                DrawBucket cand = list.get(bi);
                                if (cand.vb == vb && cand.customIb == customIb && cand.customIdxType == customIdxType) {
                                    bucket = cand;
                                    break;
                                }
                            }
                            if (bucket == null) {
                                if (bCount < list.size()) {
                                    bucket = list.get(bCount);
                                } else {
                                    bucket = new DrawBucket();
                                    list.add(bucket);
                                }
                                bucket.reset(vb, customIb, customIdxType);
                                activeBucketCounts[li] = bCount + 1;
                            }
                            bucket.add(draw.indexCount(), firstIndex, baseInstance);
                        }
                    }
                }
            }
        } finally {
            dispatcher.unlock();
        }

        if (infoCount <= 0) {
            return null;
        }

        MetalCommandEncoder enc = dev.encoder();
        GpuBufferSlice.MappedView infosView = enc.transientMemory().allocateGpuMapped(
            (long) infoCount * 24L, 256L, GpuBuffer.USAGE_VERTEX
        );
        IntBuffer infosIntBuf = infosView.data().duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        infosIntBuf.put(infosScratch, 0, infoCount * 6);
        MetalBuffer infosBuf = (MetalBuffer) infosView.slice().buffer();
        long infosOff = infosView.slice().offset();

        GpuBuffer fallbackGpu = maxShadowSeqIndices > 0 ? seqBuf.getBuffer(maxShadowSeqIndices) : null;
        MetalBuffer fallbackIb = fallbackGpu instanceof MetalBuffer mb ? mb : null;
        int fallbackType = seqBuf.type() == IndexType.INT ? MetalConst.INDEX_UINT32 : MetalConst.INDEX_UINT16;

        List<TerrainDrawFrame.Batch> solid = packBatches(
            enc, reusableLayerBuckets[ChunkSectionLayer.SOLID.ordinal()],
            activeBucketCounts[ChunkSectionLayer.SOLID.ordinal()], fallbackIb, fallbackType
        );
        List<TerrainDrawFrame.Batch> cutout = packBatches(
            enc, reusableLayerBuckets[ChunkSectionLayer.CUTOUT.ordinal()],
            activeBucketCounts[ChunkSectionLayer.CUTOUT.ordinal()], fallbackIb, fallbackType
        );
        List<TerrainDrawFrame.Batch> translucent = packBatches(
            enc, reusableLayerBuckets[ChunkSectionLayer.TRANSLUCENT.ordinal()],
            activeBucketCounts[ChunkSectionLayer.TRANSLUCENT.ordinal()], fallbackIb, fallbackType
        );
        return new Result(infosBuf, infosOff, solid, cutout, translucent, shadowSectionsIncluded);
    }

    private static boolean isSkyLayerAllZero(DataLayer dl) {
        if (dl.isDefinitelyFilledWith(0)) return true;
        if (dl.isDefinitelyHomogenous()) return false;
        byte[] bytes = dl.getData();
        int len = bytes.length;
        int i = 0;
        for (; i + 3 < len; i += 4) {
            if ((bytes[i] | bytes[i + 1] | bytes[i + 2] | bytes[i + 3]) != 0) return false;
        }
        for (; i < len; i++) {
            if (bytes[i] != 0) return false;
        }
        return true;
    }

    private static List<TerrainDrawFrame.Batch> packBatches(
        MetalCommandEncoder enc,
        ArrayList<DrawBucket> buckets,
        int bucketCount,
        MetalBuffer fallbackIb,
        int fallbackType
    ) {
        if (buckets == null || bucketCount <= 0) {
            return List.of();
        }
        List<TerrainDrawFrame.Batch> out = new ArrayList<>(bucketCount);
        for (int bi = 0; bi < bucketCount; bi++) {
            DrawBucket bucket = buckets.get(bi);
            if (bucket.drawCount <= 0) continue;
            MetalBuffer ib;
            int idxType;
            if (bucket.customIb != null) {
                ib = bucket.customIb;
                idxType = bucket.customIdxType == IndexType.INT ? MetalConst.INDEX_UINT32 : MetalConst.INDEX_UINT16;
            } else {
                if (fallbackIb == null) continue;
                ib = fallbackIb;
                idxType = fallbackType;
            }
            GpuBufferSlice.MappedView cmdView = enc.transientMemory().allocateGpuMapped(
                (long) bucket.drawCount * 20L, 16L, GpuBuffer.USAGE_INDIRECT_PARAMETERS
            );
            IntBuffer cmdBuf = cmdView.data().duplicate().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            cmdBuf.put(bucket.drawInts, 0, bucket.drawCount * 5);
            out.add(new TerrainDrawFrame.Batch(
                bucket.vb, 0L, bucket.vb.size(),
                ib, 0L, idxType,
                (MetalBuffer) cmdView.slice().buffer(), cmdView.slice().offset(), bucket.drawCount
            ));
        }
        return out;
    }
}
