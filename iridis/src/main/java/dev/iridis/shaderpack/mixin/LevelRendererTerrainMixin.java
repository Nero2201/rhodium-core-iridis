package dev.iridis.shaderpack.mixin;

import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalTexture;
import dev.rhodium.backend.MetalTextureView;
import dev.rhodium.nativebridge.MetalConst;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.rt.RtWorldSceneManager;
import dev.iridis.shaderpack.runtime.GeometryDrawCapture;
import dev.iridis.shaderpack.runtime.IridisShaderpackConfig;
import dev.iridis.shaderpack.runtime.PbrAtlasManager;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import dev.iridis.shaderpack.runtime.ShadowTerrainBatchBuilder;
import dev.iridis.shaderpack.runtime.TerrainDrawFrame;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Captures the current frame's GPU-indirect chunk batches ({@code SOLID}, {@code CUTOUT},
 * {@code TRANSLUCENT}), block texture atlas, and lightmap right before the main pass executes,
 * enabling Iridis to replay the exact GPU terrain geometry into native Metal Shadow Map and
 * {@code gbuffers_terrain}/{@code gbuffers_water} MRT render passes.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererTerrainMixin {
    @Shadow
    @Final
    private GameRenderer gameRenderer;

    @Shadow
    @Final
    private TextureManager textureManager;

    @Shadow
    @Final
    private AtlasManager atlasManager;

    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Shadow
    @Final
    private OptionsRenderState optionsRenderState;

    @Shadow
    @Final
    private EntityRenderDispatcher entityRenderDispatcher;

    @Shadow
    @Final
    private FeatureRenderDispatcher featureRenderDispatcher;

    @Shadow
    private ViewArea viewArea;

    @Shadow
    private SectionRenderDispatcher sectionRenderDispatcher;

    @Unique
    private SubmitNodeStorage iridis$playerShadowSubmits;

    @Unique
    private ShadowTerrainBatchBuilder iridis$shadowTerrainBuilder;

    @Unique
    private PbrAtlasManager iridis$pbrAtlasManager;

    private static final Identifier IRIDIS_SUN_SPRITE = Identifier.withDefaultNamespace("sun");

    @Inject(method = "shouldRenderSky", at = @At("HEAD"), cancellable = true)
    private void iridis$suppressVanillaSkyDuringFullShaderpack(CallbackInfoReturnable<Boolean> cir) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "shouldRenderClouds", at = @At("HEAD"), cancellable = true)
    private void iridis$suppressVanillaCloudsDuringFullShaderpack(CallbackInfoReturnable<Boolean> cir) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "executeWaterMask", at = @At("HEAD"), cancellable = true)
    private void iridis$suppressVanillaWaterMaskDuringFullShaderpack(
        FeatureRenderDispatcher.PreparedFrame preparedFrame,
        CallbackInfo ci
    ) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            ci.cancel();
        }
    }

    @Inject(method = "addMainPass", at = @At("HEAD"))
    private void iridis$captureTerrainIndirectBatches(
        FrameGraphBuilder frameGraphBuilder,
        FeatureRenderDispatcher.PreparedFrame preparedFrame,
        GpuBufferSlice fogUniform,
        ChunkSectionsToRender chunkSectionsToRender,
        boolean renderEntityOutline,
        CallbackInfo ci
    ) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline == null || pipeline.hasFailed() || !pipeline.hasTerrainPasses()) {
            IridisShaderpackMod.setCapturedTerrainFrame(null);
            return;
        }
        if (!(chunkSectionsToRender instanceof ChunkSectionsToRender.DrawIndirect drawIndirect)) {
            IridisShaderpackMod.setCapturedTerrainFrame(null);
            return;
        }

        DrawIndirectAccessor accessor = (DrawIndirectAccessor) (Object) drawIndirect;
        GpuBufferSlice infosSlice = accessor.iridis$chunkSectionInfos();
        if (infosSlice == null || !(infosSlice.buffer() instanceof MetalBuffer chunkInfosBuf)) {
            IridisShaderpackMod.setCapturedTerrainFrame(null);
            return;
        }

        int maxIndices = ((ChunkSectionsToRenderAccessor) chunkSectionsToRender).iridis$maxIndicesRequired();
        RenderSystem.AutoStorageIndexBuffer seqBuf = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer fallbackIdxGpu = maxIndices > 0 ? seqBuf.getBuffer(maxIndices) : null;
        MetalBuffer fallbackIdxBuf = fallbackIdxGpu instanceof MetalBuffer mb ? mb : null;
        int fallbackIdxType = seqBuf.type() == IndexType.INT ? MetalConst.INDEX_UINT32 : MetalConst.INDEX_UINT16;

        EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> groups =
            accessor.iridis$drawGroupsPerLayer();
        List<TerrainDrawFrame.Batch> solid = extractBatches(groups.get(ChunkSectionLayer.SOLID), fallbackIdxBuf, fallbackIdxType);
        List<TerrainDrawFrame.Batch> cutout = extractBatches(groups.get(ChunkSectionLayer.CUTOUT), fallbackIdxBuf, fallbackIdxType);
        List<TerrainDrawFrame.Batch> translucent = extractBatches(groups.get(ChunkSectionLayer.TRANSLUCENT), fallbackIdxBuf, fallbackIdxType);

        long atlasHandle = 0L;
        int atlasW = 0;
        int atlasH = 0;
        GpuTextureView atlasView = textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView();
        if (atlasView instanceof MetalTextureView mtv) {
            atlasHandle = mtv.handle();
            atlasW = mtv.getWidth(0);
            atlasH = mtv.getHeight(0);
        }

        long lightmapHandle = 0L;
        GpuTextureView lightmapView = gameRenderer.lightmap();
        if (lightmapView instanceof MetalTextureView lm) {
            lightmapHandle = lm.handle();
        }

        TerrainDrawFrame.CelestialSprites celestials = captureCelestials();

        // Build 360-degree shadow-range indirect terrain batches (includes behind-camera trees & hills!)
        MetalBuffer shadowInfosBuf = null;
        long shadowInfosOff = 0L;
        List<TerrainDrawFrame.Batch> shadowSolid = null;
        List<TerrainDrawFrame.Batch> shadowCutout = null;
        List<TerrainDrawFrame.Batch> shadowTranslucent = null;
        int shadowSectionCount = 0;
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev != null && pipeline.hasShadowPass() && viewArea != null && sectionRenderDispatcher != null) {
            if (iridis$shadowTerrainBuilder == null) {
                iridis$shadowTerrainBuilder = new ShadowTerrainBatchBuilder();
            }
            Minecraft mc = Minecraft.getInstance();
            ShadowTerrainBatchBuilder.Result shadowData = iridis$shadowTerrainBuilder.build(
                dev, pipeline, mc != null ? mc.level : null, viewArea, sectionRenderDispatcher,
                levelRenderState != null ? levelRenderState.cameraRenderState : null,
                optionsRenderState, seqBuf, maxIndices
            );
            if (shadowData != null) {
                shadowInfosBuf = shadowData.infosBuf();
                shadowInfosOff = shadowData.infosOffset();
                shadowSolid = shadowData.solid();
                shadowCutout = shadowData.cutout();
                shadowTranslucent = shadowData.translucent();
                shadowSectionCount = shadowData.shadowSectionCount();
            }
        }

        // Resolve optional LabPBR / OldPBR *_n.png & *_s.png atlases (0-cost when vanilla textures are active).
        PbrAtlasManager.Handles pbrHandles = PbrAtlasManager.Handles.NONE;
        if (dev != null && atlasHandle != 0L && atlasManager != null) {
            try {
                if (iridis$pbrAtlasManager == null) {
                    iridis$pbrAtlasManager = new PbrAtlasManager();
                }
                pbrHandles = iridis$pbrAtlasManager.resolveForBlocksAtlas(
                    dev, atlasManager.getAtlasOrThrow(AtlasIds.BLOCKS), atlasHandle, atlasW, atlasH
                );
            } catch (Throwable ignored) {}
        }

        // Build hardware RT 360-degree BLAS/TLAS scene when Iridis RT is active
        RtWorldSceneManager.FrameScene rtScene = null;
        if (dev != null && pipeline.isRayTracingActive() && viewArea != null && sectionRenderDispatcher != null) {
            CameraRenderState camState = levelRenderState != null ? levelRenderState.cameraRenderState : null;
            if (camState != null && camState.pos != null) {
                var u = pipeline.uniforms();
                int heldLvl = Math.max(u.heldBlockLightValue, u.heldBlockLightValue2);
                int heldItem = u.heldBlockLightValue >= u.heldBlockLightValue2 ? u.heldItemId : u.heldItemId2;
                rtScene = pipeline.rtRenderer().sceneManager().buildFrameScene(
                    viewArea, sectionRenderDispatcher,
                    camState.pos.x, camState.pos.y, camState.pos.z,
                    pipeline.rtRenderer().rtRadiusChunks(),
                    heldLvl, heldItem
                );
            }
        }

        IridisShaderpackMod.setCapturedTerrainFrame(new TerrainDrawFrame(
            chunkInfosBuf,
            infosSlice.offset(),
            solid,
            cutout,
            translucent,
            atlasHandle,
            lightmapHandle,
            atlasW,
            atlasH,
            celestials,
            shadowInfosBuf,
            shadowInfosOff,
            shadowSolid,
            shadowCutout,
            shadowTranslucent,
            shadowSectionCount,
            pbrHandles.normalTexHandle(),
            pbrHandles.specularTexHandle(),
            rtScene
        ));
    }

    private TerrainDrawFrame.CelestialSprites captureCelestials() {
        if (atlasManager == null || levelRenderState == null || levelRenderState.skyRenderState == null) {
            return null;
        }
        try {
            TextureAtlas celAtlas = atlasManager.getAtlasOrThrow(AtlasIds.CELESTIALS);
            GpuTextureView celView = celAtlas.getTexture().textureView();
            if (!(celView instanceof MetalTextureView celMtv)) {
                return null;
            }
            SkyRenderState sky = levelRenderState.skyRenderState;
            TextureAtlasSprite sun = celAtlas.getSprite(IRIDIS_SUN_SPRITE);
            MoonPhase phase = sky.moonPhase != null ? sky.moonPhase : MoonPhase.FULL_MOON;
            TextureAtlasSprite moon = celAtlas.getSprite(
                Identifier.withDefaultNamespace("moon/" + phase.getSerializedName())
            );
            float rainAlpha = Math.clamp(sky.rainBrightness, 0.0f, 1.0f);
            return new TerrainDrawFrame.CelestialSprites(
                celMtv.handle(),
                sun.getU0(), sun.getV0(), sun.getU1(), sun.getV1(),
                moon.getU0(), moon.getV0(), moon.getU1(), moon.getV1(),
                sky.sunAngle,
                sky.moonAngle,
                rainAlpha
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Inject(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
            shift = At.Shift.BEFORE
        )
    )
    private void iridis$enableWorldDrawCapture(
        GraphicsResourceAllocator resourceAllocator,
        boolean renderBlockOutline,
        CameraRenderState cameraRenderState,
        GpuBufferSlice fogUniform,
        boolean renderEntityOutline,
        CallbackInfo ci
    ) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev != null && pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            dev.setDrawInterceptor(IridisShaderpackMod.geometryCapture());
        }
    }

    @Inject(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
            shift = At.Shift.AFTER
        )
    )
    private void iridis$disableWorldDrawCapture(
        GraphicsResourceAllocator resourceAllocator,
        boolean renderBlockOutline,
        CameraRenderState cameraRenderState,
        GpuBufferSlice fogUniform,
        boolean renderEntityOutline,
        CallbackInfo ci
    ) {
        IridisShaderpackMod.geometryCapture().setScope(GeometryDrawCapture.Scope.NONE);
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev != null) {
            dev.setDrawInterceptor(null);
        }
    }

    @Inject(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;close()V",
            shift = At.Shift.AFTER
        )
    )
    private void iridis$executeWorldShaderpack(
        GraphicsResourceAllocator resourceAllocator,
        boolean renderBlockOutline,
        CameraRenderState cameraRenderState,
        GpuBufferSlice fogUniform,
        boolean renderEntityOutline,
        CallbackInfo ci
    ) {
        GeometryDrawCapture capture = IridisShaderpackMod.geometryCapture();
        capture.setScope(GeometryDrawCapture.Scope.NONE);
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev != null) {
            dev.setDrawInterceptor(null);
        }

        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        TerrainDrawFrame terrain = IridisShaderpackMod.consumeCapturedTerrainFrame();
        RenderTarget target = gameRenderer != null ? gameRenderer.mainRenderTarget() : null;
        if (pipeline == null || pipeline.hasFailed() || target == null) return;

        // Capture animated first-person player model strictly for the shadow map (FeatureRenderDispatcher
        // is idle right after world PreparedFrame.close(), and BEFORE uploadTerrainBuffersToGpu()).
        if (dev != null && pipeline.hasShadowPass() && pipeline.hasTerrainPasses() && pipeline.shadowPlayerEnabled()) {
            iridis$captureFirstPersonPlayerShadow(cameraRenderState, capture, target, dev);
        }

        if (target.getColorTexture() instanceof MetalTexture metalColor) {
            MetalTexture metalDepth = target.getDepthTexture() instanceof MetalTexture md ? md : null;
            IridisShaderpackConfig cfg = IridisShaderpackMod.config();
            boolean useMetalFx = cfg != null && cfg.metalFxEnabled();
            boolean useTemporalMetalFx = cfg != null && cfg.metalFxMode() == IridisShaderpackConfig.MetalFxMode.TEMPORAL;
            boolean useFrameGen = cfg != null && cfg.frameGeneration();
            float scale = resolveEffectiveRenderScale(cfg);
            // Phase A: Runs BEFORE uploadTerrainBuffersToGpu() so all captured UberGpuBuffer slices are 100% live!
            // Leaves colortex* + depthtex0 open for Phase B (gbuffers_hand in renderItemInHand) and Phase C (composite/final/MetalFX).
            pipeline.executeWorldPreComposite(
                metalColor, metalDepth, terrain,
                capture.vertexPool(),
                capture.worldOpaqueDraws(), capture.worldTranslucentDraws(), capture.playerShadowDraws(),
                useMetalFx, useTemporalMetalFx, useFrameGen, scale, true
            );
            if (!pipeline.hasTerrainPasses()) {
                pipeline.finishWorldFrame(metalColor);
            }
        }
    }

    @Unique
    private void iridis$captureFirstPersonPlayerShadow(
        CameraRenderState cameraRenderState,
        GeometryDrawCapture capture,
        RenderTarget target,
        MetalDevice dev
    ) {
        if (cameraRenderState == null || !cameraRenderState.isFirstPerson || cameraRenderState.pos == null
            || cameraRenderState.viewRotationMatrix == null) {
            return;
        }
        if (entityRenderDispatcher == null || featureRenderDispatcher == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc != null ? mc.player : null;
        if (player == null || player.isSpectator() || player.isInvisible()) {
            return;
        }
        GpuTextureView colorView = target.getColorTextureView();
        GpuTextureView depthView = target.getDepthTextureView();
        if (colorView == null || depthView == null) {
            return;
        }

        if (iridis$playerShadowSubmits == null) {
            iridis$playerShadowSubmits = new SubmitNodeStorage();
        }
        capture.clearPlayerShadowDraws();
        Matrix4fStack mvStack = RenderSystem.getModelViewStack();
        mvStack.pushMatrix().mul(cameraRenderState.viewRotationMatrix);
        try {
            EntityRenderState playerState = entityRenderDispatcher.extractEntity(player, cameraRenderState.cameraEntityPartialTicks);
            if (playerState == null) {
                return;
            }
            // Strip floating nametag & vanilla ground blob shadow so only solid player geometry casts shadows.
            playerState.nameTag = null;
            playerState.shadowRadius = 0.0f;
            playerState.shadowPieces.clear();

            Vec3 camPos = cameraRenderState.pos;
            PoseStack poseStack = new PoseStack();
            entityRenderDispatcher.submit(
                playerState,
                cameraRenderState,
                playerState.x - camPos.x,
                playerState.y - camPos.y,
                playerState.z - camPos.z,
                poseStack,
                iridis$playerShadowSubmits
            );

            capture.setScope(GeometryDrawCapture.Scope.SHADOW_PLAYER);
            dev.setDrawInterceptor(capture);
            try (
                FeatureRenderDispatcher.PreparedFrame playerPf = featureRenderDispatcher.prepareFrame(iridis$playerShadowSubmits);
                RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "iridis_player_shadow", RenderPassLayouts.COLOR_DEPTH, colorView, depthView
                )
            ) {
                RenderSystem.bindDefaultUniforms(pass);
                FeatureRenderDispatcher.renderAllFeatures(pass, playerPf);
            }
        } catch (Throwable ignored) {
            // Never disrupt frame rendering if a modded player renderer rejects off-camera extraction.
        } finally {
            iridis$playerShadowSubmits.drainPhases(phase -> {});
            capture.setScope(GeometryDrawCapture.Scope.NONE);
            dev.setDrawInterceptor(null);
            mvStack.popMatrix();
        }
    }

    private static float resolveEffectiveRenderScale(IridisShaderpackConfig cfg) {
        if (cfg == null || !cfg.metalFxEnabled()) {
            return 1.0f;
        }
        if (cfg.dynamicResolution()) {
            MetalDevice dev = RhodiumCoreMod.activeDevice();
            if (dev != null) {
                return dev.scaleController().currentScale();
            }
        }
        return cfg.renderScale();
    }

    private static List<TerrainDrawFrame.Batch> extractBatches(
        List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect> rawList,
        MetalBuffer fallbackIdxBuf,
        int fallbackIdxType
    ) {
        if (rawList == null || rawList.isEmpty()) {
            return List.of();
        }
        List<TerrainDrawFrame.Batch> out = new ArrayList<>(rawList.size());
        for (var g : rawList) {
            if (g.drawCount() <= 0) continue;
            GpuBufferSlice vbSlice = g.vertexBuffer();
            GpuBufferSlice cmdSlice = g.indirectCommandBuffer();
            if (vbSlice == null || cmdSlice == null) continue;
            if (!(vbSlice.buffer() instanceof MetalBuffer vb) || !(cmdSlice.buffer() instanceof MetalBuffer cmd)) {
                continue;
            }
            GpuBufferSlice ibSlice = g.indexBuffer();
            MetalBuffer ib;
            long ibOff;
            int idxType;
            if (ibSlice != null && ibSlice.buffer() instanceof MetalBuffer customIb) {
                ib = customIb;
                // ChunkSectionsToRender$DrawIndirect always binds the index buffer at offset 0;
                // per-section offsets are encoded in each IndexedDraw's firstIndex field.
                ibOff = 0L;
                idxType = (g.indexType() != null ? g.indexType() == IndexType.INT : fallbackIdxType == MetalConst.INDEX_UINT32)
                    ? MetalConst.INDEX_UINT32 : MetalConst.INDEX_UINT16;
            } else {
                if (fallbackIdxBuf == null) continue;
                ib = fallbackIdxBuf;
                ibOff = 0L;
                idxType = fallbackIdxType;
            }
            out.add(new TerrainDrawFrame.Batch(
                vb, vbSlice.offset(), vbSlice.length(),
                ib, ibOff, idxType,
                cmd, cmdSlice.offset(), g.drawCount()
            ));
        }
        return out;
    }
}
