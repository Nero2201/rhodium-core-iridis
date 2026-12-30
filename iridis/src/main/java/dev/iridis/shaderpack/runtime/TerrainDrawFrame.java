package dev.iridis.shaderpack.runtime;

import dev.iridis.shaderpack.rt.RtWorldSceneManager;
import dev.rhodium.backend.MetalBuffer;
import java.util.List;

/**
 * Per-frame snapshot of Minecraft 26.4's GPU-indirect chunk section draw batches captured from
 * {@code ChunkSectionsToRender$DrawIndirect} so Iridis can replay the exact same GPU terrain
 * geometry directly into native Metal Shadow Map ({@code shadow.vsh/.fsh}), G-Buffer MRT
 * ({@code gbuffers_terrain} / {@code gbuffers_water}), and Metal 4 Hardware Ray Tracing passes
 * with zero CPU re-meshing.
 */
public record TerrainDrawFrame(
    MetalBuffer chunkSectionInfos,
    long chunkSectionInfosOffset,
    List<Batch> solidBatches,
    List<Batch> cutoutBatches,
    List<Batch> translucentBatches,
    long blocksAtlasTexHandle,
    long lightmapTexHandle,
    int atlasWidth,
    int atlasHeight,
    CelestialSprites celestials,
    MetalBuffer shadowChunkSectionInfos,
    long shadowChunkSectionInfosOffset,
    List<Batch> shadowSolidBatches,
    List<Batch> shadowCutoutBatches,
    List<Batch> shadowTranslucentBatches,
    int shadowSectionCount,
    long normalAtlasTexHandle,
    long specularAtlasTexHandle,
    RtWorldSceneManager.FrameScene rtScene
) {
    public TerrainDrawFrame(
        MetalBuffer chunkSectionInfos,
        long chunkSectionInfosOffset,
        List<Batch> solidBatches,
        List<Batch> cutoutBatches,
        List<Batch> translucentBatches,
        long blocksAtlasTexHandle,
        long lightmapTexHandle,
        int atlasWidth,
        int atlasHeight,
        CelestialSprites celestials,
        MetalBuffer shadowChunkSectionInfos,
        long shadowChunkSectionInfosOffset,
        List<Batch> shadowSolidBatches,
        List<Batch> shadowCutoutBatches,
        List<Batch> shadowTranslucentBatches,
        int shadowSectionCount,
        long normalAtlasTexHandle,
        long specularAtlasTexHandle
    ) {
        this(
            chunkSectionInfos, chunkSectionInfosOffset, solidBatches, cutoutBatches, translucentBatches,
            blocksAtlasTexHandle, lightmapTexHandle, atlasWidth, atlasHeight, celestials,
            shadowChunkSectionInfos, shadowChunkSectionInfosOffset, shadowSolidBatches, shadowCutoutBatches,
            shadowTranslucentBatches, shadowSectionCount, normalAtlasTexHandle, specularAtlasTexHandle, null
        );
    }
    public TerrainDrawFrame(
        MetalBuffer chunkSectionInfos,
        long chunkSectionInfosOffset,
        List<Batch> solidBatches,
        List<Batch> cutoutBatches,
        List<Batch> translucentBatches,
        long blocksAtlasTexHandle,
        long lightmapTexHandle,
        int atlasWidth,
        int atlasHeight,
        CelestialSprites celestials,
        MetalBuffer shadowChunkSectionInfos,
        long shadowChunkSectionInfosOffset,
        List<Batch> shadowSolidBatches,
        List<Batch> shadowCutoutBatches,
        List<Batch> shadowTranslucentBatches,
        int shadowSectionCount
    ) {
        this(
            chunkSectionInfos, chunkSectionInfosOffset, solidBatches, cutoutBatches, translucentBatches,
            blocksAtlasTexHandle, lightmapTexHandle, atlasWidth, atlasHeight, celestials,
            shadowChunkSectionInfos, shadowChunkSectionInfosOffset, shadowSolidBatches, shadowCutoutBatches,
            shadowTranslucentBatches, shadowSectionCount, 0L, 0L
        );
    }
    public TerrainDrawFrame(
        MetalBuffer chunkSectionInfos,
        long chunkSectionInfosOffset,
        List<Batch> solidBatches,
        List<Batch> cutoutBatches,
        List<Batch> translucentBatches,
        long blocksAtlasTexHandle,
        long lightmapTexHandle,
        int atlasWidth,
        int atlasHeight
    ) {
        this(
            chunkSectionInfos, chunkSectionInfosOffset, solidBatches, cutoutBatches, translucentBatches,
            blocksAtlasTexHandle, lightmapTexHandle, atlasWidth, atlasHeight, null,
            null, 0L, null, null, null, 0
        );
    }

    public TerrainDrawFrame(
        MetalBuffer chunkSectionInfos,
        long chunkSectionInfosOffset,
        List<Batch> solidBatches,
        List<Batch> cutoutBatches,
        List<Batch> translucentBatches,
        long blocksAtlasTexHandle,
        long lightmapTexHandle,
        int atlasWidth,
        int atlasHeight,
        CelestialSprites celestials
    ) {
        this(
            chunkSectionInfos, chunkSectionInfosOffset, solidBatches, cutoutBatches, translucentBatches,
            blocksAtlasTexHandle, lightmapTexHandle, atlasWidth, atlasHeight, celestials,
            null, 0L, null, null, null, 0
        );
    }

    public TerrainDrawFrame(
        MetalBuffer chunkSectionInfos,
        long chunkSectionInfosOffset,
        List<Batch> solidBatches,
        List<Batch> cutoutBatches,
        List<Batch> translucentBatches,
        long blocksAtlasTexHandle,
        long lightmapTexHandle,
        int atlasWidth,
        int atlasHeight,
        CelestialSprites celestials,
        MetalBuffer shadowChunkSectionInfos,
        long shadowChunkSectionInfosOffset,
        List<Batch> shadowSolidBatches,
        List<Batch> shadowCutoutBatches,
        List<Batch> shadowTranslucentBatches
    ) {
        this(
            chunkSectionInfos, chunkSectionInfosOffset, solidBatches, cutoutBatches, translucentBatches,
            blocksAtlasTexHandle, lightmapTexHandle, atlasWidth, atlasHeight, celestials,
            shadowChunkSectionInfos, shadowChunkSectionInfosOffset, shadowSolidBatches, shadowCutoutBatches,
            shadowTranslucentBatches, 0
        );
    }

    public MetalBuffer effectiveShadowInfos() {
        return shadowChunkSectionInfos != null ? shadowChunkSectionInfos : chunkSectionInfos;
    }

    public long effectiveShadowInfosOffset() {
        return shadowChunkSectionInfos != null ? shadowChunkSectionInfosOffset : chunkSectionInfosOffset;
    }

    public List<Batch> effectiveShadowSolidBatches() {
        return shadowSolidBatches != null ? shadowSolidBatches : solidBatches;
    }

    public List<Batch> effectiveShadowCutoutBatches() {
        return shadowCutoutBatches != null ? shadowCutoutBatches : cutoutBatches;
    }

    public List<Batch> effectiveShadowTranslucentBatches() {
        return shadowTranslucentBatches != null ? shadowTranslucentBatches : translucentBatches;
    }

    public record CelestialSprites(
        long atlasTexHandle,
        float sunU0, float sunV0, float sunU1, float sunV1,
        float moonU0, float moonV0, float moonU1, float moonV1,
        float sunAngleRad,
        float moonAngleRad,
        float rainAlpha
    ) {}

    public record Batch(
        MetalBuffer vertexBuffer,
        long vertexBufferOffset,
        long vertexBufferLength,
        MetalBuffer indexBuffer,
        long indexBufferOffset,
        int indexType,
        MetalBuffer indirectBuffer,
        long indirectOffset,
        int drawCount
    ) {}

    public boolean hasAnyBatches() {
        return !solidBatches.isEmpty() || !cutoutBatches.isEmpty() || !translucentBatches.isEmpty();
    }
}
