package dev.iridis.shaderpack.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalTexture;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.runtime.CustomUniformEngine;
import dev.iridis.shaderpack.runtime.FrameUniforms;
import dev.iridis.shaderpack.runtime.GeometryDrawCapture;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Minecraft 26.4's {@link GameRenderer#renderLevel()} lifecycle to populate real Iris/OptiFine
 * per-frame uniforms (matrices, camera, sun/moon vectors, weather, fog, sky, dimension, player
 * state) and execute the active shaderpack's post-processing + MetalFX pipeline natively on Metal.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererShaderMixin {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private GameRenderState gameRenderState;

    @Shadow
    @Final
    private Projection hudProjection;

    @Shadow
    public abstract RenderTarget mainRenderTarget();

    private float iridis$lastSkyAngle01 = 0.0f;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void iridis$beginWorldFrame(CallbackInfo ci) {
        RenderTarget target = mainRenderTarget();
        if (target == null) return;

        String dimFolder = resolveDimensionFolder(minecraft.level);
        ShaderPackPipeline pipeline = IridisShaderpackMod.ensureActivePipeline(target.width, target.height, dimFolder);
        if (pipeline == null) return;

        pipeline.beginFrame(target.width, target.height);
        long mainColorHandle = target.getColorTexture() instanceof MetalTexture mt ? mt.handle() : 0L;
        IridisShaderpackMod.geometryCapture().beginFrame(
            mainColorHandle, pipeline.hasShadowPass(), pipeline.activeProperties()
        );
        populateLiveUniforms(pipeline);
    }

    @ModifyArg(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"
        ),
        index = 0
    )
    private Matrix4f iridis$captureBobbedProjection(Matrix4f levelProjection) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline != null && !pipeline.hasFailed() && levelProjection != null) {
            FrameUniforms u = pipeline.uniforms();
            CameraRenderState cam = gameRenderState.levelRenderState.cameraRenderState;
            Matrix4f revToGl = new Matrix4f().m22(-2.0f).m32(1.0f);
            if (cam != null && cam.projectionMatrix != null) {
                // MC 26.4 multiplies view-bobbing / hurt-bobbing into levelProjection (P_pure * Bob).
                // Iris/OptiFine shaderpacks (e.g. Complementary's iProjDiag ScreenToView) require a
                // pure diagonal gbufferProjection and expect Bob inside gbufferModelView (Bob * V).
                // Factoring Bob = P_pure^-1 * levelProjection preserves exact clip positions (P * Bob * V)
                // while eliminating reflection/SSR sway during movement!
                Matrix4f bob = new Matrix4f(cam.projectionMatrix).invert().mul(levelProjection);
                u.bobMatrix.set(bob);
                u.projection.set(revToGl).mul(cam.projectionMatrix);
                if (cam.viewRotationMatrix != null) {
                    u.modelView.set(bob).mul(cam.viewRotationMatrix);
                }
                u.updateCelestialVectorsAndShadowMatrices(
                    iridis$lastSkyAngle01, pipeline.sunPathRotation(), pipeline.shadowDistance(), pipeline.shadowIntervalSize()
                );
            } else {
                u.projection.set(revToGl).mul(levelProjection);
            }
            u.recomputeDerivedMatrices();
        }
        return levelProjection;
    }

    @Inject(method = "renderItemInHand", at = @At("HEAD"))
    private void iridis$beginHandCapture(
        CameraRenderState cameraRenderState,
        PlayerRenderState playerRenderState,
        GpuTextureView depthView,
        CallbackInfo ci
    ) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (pipeline == null || pipeline.hasFailed() || !pipeline.hasPendingCompositeFrame() || !pipeline.hasTerrainPasses() || dev == null) {
            return;
        }
        GeometryDrawCapture cap = IridisShaderpackMod.geometryCapture();
        cap.clearHandDraws();
        int handItemId = 0;
        LocalPlayer player = minecraft.player;
        if (player != null) {
            ItemStack activeStack = !player.getMainHandItem().isEmpty() ? player.getMainHandItem() : player.getOffhandItem();
            handItemId = resolveCurrentRenderedItemId(pipeline.activeProperties(), activeStack);
        }
        cap.setHandItemId(handItemId);
        cap.setScope(GeometryDrawCapture.Scope.HAND);
        dev.setDrawInterceptor(cap);
    }

    @Inject(method = "renderItemInHand", at = @At("RETURN"))
    private void iridis$executeHandShaderPass(
        CameraRenderState cameraRenderState,
        PlayerRenderState playerRenderState,
        GpuTextureView depthView,
        CallbackInfo ci
    ) {
        GeometryDrawCapture cap = IridisShaderpackMod.geometryCapture();
        cap.setScope(GeometryDrawCapture.Scope.NONE);
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev != null) {
            dev.setDrawInterceptor(null);
        }
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline == null || pipeline.hasFailed() || !pipeline.hasPendingCompositeFrame() || !pipeline.hasTerrainPasses()) {
            return;
        }
        Matrix4f handProjGl = new Matrix4f().m22(-2.0f).m32(1.0f).mul(hudProjection.getMatrix(new Matrix4f()));
        pipeline.executeHandPass(cap.vertexPool(), cap.handOpaqueDraws(), cap.handTranslucentDraws(), handProjGl);
    }

    @Inject(
        method = "render3dHud",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V",
            shift = At.Shift.AFTER
        )
    )
    private void iridis$finishWorldFrameAfterHand(
        CameraRenderState cameraRenderState,
        PlayerRenderState playerRenderState,
        OptionsRenderState optionsRenderState,
        boolean has3dHud,
        CallbackInfo ci
    ) {
        iridis$flushPendingCompositeFrame();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void iridis$cleanupWorldFrame(CallbackInfo ci) {
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev != null) {
            dev.setDrawInterceptor(null);
        }
        IridisShaderpackMod.geometryCapture().setScope(GeometryDrawCapture.Scope.NONE);
        iridis$flushPendingCompositeFrame();
        IridisShaderpackMod.consumeCapturedTerrainFrame();
    }

    private void iridis$flushPendingCompositeFrame() {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        RenderTarget target = mainRenderTarget();
        if (pipeline != null && !pipeline.hasFailed() && pipeline.hasPendingCompositeFrame()
            && target != null && target.getColorTexture() instanceof MetalTexture metalColor) {
            pipeline.finishWorldFrame(metalColor);
        }
    }

    private void populateLiveUniforms(ShaderPackPipeline pipeline) {
        FrameUniforms u = pipeline.uniforms();
        LevelRenderState lrs = gameRenderState.levelRenderState;
        CameraRenderState cam = lrs.cameraRenderState;
        SkyRenderState sky = lrs.skyRenderState;

        if (cam != null) {
            u.bobMatrix.identity();
            if (cam.viewRotationMatrix != null) {
                u.modelView.set(cam.viewRotationMatrix);
            }
            if (cam.projectionMatrix != null) {
                // Convert MC 26.4 reversed-Z [0..1] projection (z_rev=1 near, 0 far) into standard
                // OpenGL [-1..1] projection (z_gl = 1 - 2*z_rev: -1 near, +1 far) expected by Iris packs.
                Matrix4f revToGl = new Matrix4f().m22(-2.0f).m32(1.0f);
                u.projection.set(revToGl).mul(cam.projectionMatrix);
            }
            if (cam.pos != null) {
                u.setCameraPosition(cam.pos.x, cam.pos.y, cam.pos.z);
            }
            u.near = 0.05f;
            if (minecraft.options != null) {
                // OptiFine/Iris uniform `far` is the chunk render distance in blocks (renderDistance * 16),
                // NOT MC 26.4's extended depthFar clip plane (4x renderDistance / cloudRange * 16).
                // Matching Iris's convention restores exact atmospheric haze & border fog at the horizon!
                u.far = Math.max(32.0f, minecraft.options.getEffectiveRenderDistance() * 16.0f);
            } else if (cam.depthFar > 0.0f) {
                u.far = cam.depthFar;
            }
            u.firstPersonCamera = cam.isFirstPerson ? 1 : 0;
            u.isEyeInWater = switch (cam.fogType) {
                case WATER -> 1;
                case LAVA -> 2;
                case POWDER_SNOW -> 3;
                default -> 0;
            };
            FogData fog = cam.fogData;
            if (fog != null) {
                if (fog.color != null) {
                    u.fogColor.set(fog.color.x, fog.color.y, fog.color.z);
                }
                float fStart = fog.environmentalStart;
                float fEnd = Math.max(fStart + 0.001f, fog.environmentalEnd);
                u.fogParams.set(fStart, fEnd, 1.0f / fEnd, 1.0f / Math.max(0.001f, fEnd - fStart));
            }
        }

        ClientLevel level = minecraft.level;
        boolean isOverworld = level == null || Level.OVERWORLD.equals(level.dimension());
        if (sky != null) {
            Vector3fc sc = sky.skyColor;
            if (sc != null) {
                u.skyColor.set(sc.x(), sc.y(), sc.z());
            }
            if (isOverworld && sky.moonPhase != null) {
                u.moonPhase = sky.moonPhase.index();
            } else if (!isOverworld) {
                u.moonPhase = 0;
            }
            // SkyRenderState.sunAngle is in radians (0..2pi); normalize to [0, 1).
            // In Nether & End, Iris keeps a fixed zenith angle (0.25) so shadow matrices remain finite & stable.
            float skyAngle01;
            if (isOverworld) {
                skyAngle01 = (float) ((sky.sunAngle / (Math.PI * 2.0)) % 1.0);
                if (skyAngle01 < 0.0f || Float.isNaN(skyAngle01)) skyAngle01 = 0.0f;
            } else {
                skyAngle01 = 0.0f; // optiSun = 0.25 (noon zenith)
            }
            iridis$lastSkyAngle01 = skyAngle01;
            u.updateCelestialVectorsAndShadowMatrices(
                skyAngle01, pipeline.sunPathRotation(), pipeline.shadowDistance(), pipeline.shadowIntervalSize()
            );
        }

        if (level != null) {
            long clockTicks = level.getDefaultClockTime();
            u.worldTime = (int) (Math.floorMod(clockTicks, 24000L));
            u.worldDay = (int) Math.floorDiv(clockTicks, 24000L);
            float pt = lrs.worldPartialTicks;
            u.rainStrength = isOverworld ? Math.clamp(level.getRainLevel(pt), 0.0f, 1.0f) : 0.0f;
            u.thunderStrength = isOverworld ? Math.clamp(level.getThunderLevel(pt), 0.0f, 1.0f) : 0.0f;

            BlockPos eyePos = (cam != null && cam.blockPos != null) ? cam.blockPos : BlockPos.ZERO;
            int blockLight = level.getBrightness(LightLayer.BLOCK, eyePos);
            int skyLight = isOverworld ? level.getBrightness(LightLayer.SKY, eyePos) : 0;
            u.eyeBrightnessX = blockLight * 16;
            u.eyeBrightnessY = skyLight * 16;
            u.cloudHeight = isOverworld ? 192.0f : Float.NaN;
            try {
                var biomeHolder = level.getBiome(eyePos);
                biomeHolder.unwrapKey().ifPresent(k -> u.biomeId = CustomUniformEngine.biomeIdForPath(k.identifier().getPath()));
                var biome = biomeHolder.value();
                u.biomeTemperature = biome.getBaseTemperature();
                var precip = biome.getPrecipitationAt(eyePos, level.getSeaLevel());
                u.biomePrecipitation = switch (precip) {
                    case NONE -> 0;
                    case RAIN -> 1;
                    case SNOW -> 2;
                };
            } catch (Throwable ignored) {
                // Keep previous biome values safely.
            }
        } else if (lrs.weatherRenderState != null) {
            u.rainStrength = Math.clamp(lrs.weatherRenderState.intensity, 0.0f, 1.0f);
            u.cloudHeight = 192.0f;
        }

        LocalPlayer player = minecraft.player;
        if (player != null) {
            u.nightVision = player.hasEffect(MobEffects.NIGHT_VISION) ? 1.0f : 0.0f;
            u.blindness = player.hasEffect(MobEffects.BLINDNESS) ? 1.0f : 0.0f;
            u.darknessFactor = player.hasEffect(MobEffects.DARKNESS) ? 1.0f : 0.0f;
            u.darknessLightFactor = u.darknessFactor;
            var look = player.getLookAngle();
            u.playerLookVector.set((float) look.x, (float) look.y, (float) look.z);

            var props = pipeline.activeProperties();
            ItemStack mainHand = player.getMainHandItem();
            ItemStack offHand = player.getOffhandItem();
            u.heldItemId = resolveHeldItemId(props, mainHand);
            u.heldBlockLightValue = resolveHeldLightValue(mainHand);
            u.heldItemId2 = resolveHeldItemId(props, offHand);
            u.heldBlockLightValue2 = resolveHeldLightValue(offHand);
            u.playerHealth = player.getHealth();
            u.playerMaxHealth = player.getMaxHealth();
            u.playerMood = player.getCurrentMood();
            u.playerHurt = player.hurtTime > 0;
            u.playerSneaking = player.isShiftKeyDown();
            u.playerSprinting = player.isSprinting();
            u.playerOnGround = player.onGround();
            u.playerBurning = player.isOnFire();
            u.playerInvisible = player.isInvisible();
        } else {
            u.nightVision = 0.0f;
            u.blindness = 0.0f;
            u.darknessFactor = 0.0f;
            u.darknessLightFactor = 0.0f;
            u.heldItemId = 0;
            u.heldBlockLightValue = 0;
            u.heldItemId2 = 0;
            u.heldBlockLightValue2 = 0;
        }

        if (minecraft.options != null) {
            u.screenBrightness = minecraft.options.gamma().get().floatValue();
        }
        if (gameRenderState.guiRenderState != null) {
            u.hideGUI = gameRenderState.guiRenderState.isHudHidden ? 1 : 0;
        }

        u.updateSmoothedValues();
        u.recomputeDerivedMatrices();
    }

    private static int resolveCurrentRenderedItemId(dev.iridis.shaderpack.pack.ShaderProperties props, ItemStack stack) {
        if (props == null || stack == null || stack.isEmpty()) return 0;
        // Iris IPBR (e.g. Complementary irisIPBR.glsl) checks block.properties IDs (< 30000) first for BlockItems
        // (e.g. torch=10496 -> emissive glowing flame in hand!), falling back to item.properties (>= 44000).
        if (stack.getItem() instanceof BlockItem bi) {
            var blockKey = BuiltInRegistries.BLOCK.getKey(bi.getBlock());
            if (blockKey != null) {
                int bid = props.blockId(blockKey.toString(), -1);
                if (bid >= 0) return bid;
                bid = props.blockId(blockKey.getPath(), -1);
                if (bid >= 0) return bid;
            }
        }
        return resolveHeldItemId(props, stack);
    }

    private static int resolveHeldItemId(dev.iridis.shaderpack.pack.ShaderProperties props, ItemStack stack) {
        if (props == null) return 0;
        if (stack == null || stack.isEmpty()) {
            int air = props.itemId("minecraft:air", -1);
            return air >= 0 ? air : props.itemId("air", 0);
        }
        var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (key == null) return 0;
        int id = props.itemId(key.toString(), -1);
        if (id >= 0) return id;
        id = props.itemId(key.getPath(), -1);
        if (id >= 0) return id;
        if (stack.getItem() instanceof BlockItem bi) {
            var bk = BuiltInRegistries.BLOCK.getKey(bi.getBlock());
            if (bk != null) {
                id = props.blockId(bk.toString(), -1);
                if (id >= 0) return id;
                id = props.blockId(bk.getPath(), -1);
                if (id >= 0) return id;
            }
        }
        return 0;
    }

    private static int resolveHeldLightValue(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return 0;
        Item item = stack.getItem();
        if (item instanceof BlockItem bi) {
            int emit = Math.clamp(bi.getBlock().defaultBlockState().getLightEmission(), 0, 15);
            if (emit > 0) return emit;
        }
        if (item == Items.LAVA_BUCKET) return 15;
        if (item == Items.NETHER_STAR) return 14;
        if (item == Items.END_CRYSTAL) return 12;
        if (item == Items.BLAZE_ROD || item == Items.GLOW_BERRIES) return 10;
        if (item == Items.BLAZE_POWDER || item == Items.GLOW_INK_SAC
            || item == Items.GLOWSTONE_DUST || item == Items.SPECTRAL_ARROW
            || item == Items.MAGMA_CREAM || item == Items.ENDER_EYE
            || item == Items.ENCHANTED_GOLDEN_APPLE || item == Items.FIRE_CHARGE) {
            return 8;
        }
        return 0;
    }

    private static String resolveDimensionFolder(ClientLevel level) {
        if (level == null) return "world0";
        var key = level.dimension();
        if (Level.NETHER.equals(key)) return "world-1";
        if (Level.END.equals(key)) return "world1";
        return "world0";
    }
}
