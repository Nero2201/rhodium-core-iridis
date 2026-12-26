package dev.iridis.shaderpack.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.runtime.GeometryDrawCapture;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Scopes opaque and translucent {@link FeatureRenderDispatcher.PreparedFrame} draws into
 * {@link GeometryDrawCapture} during world rendering while preserving {@link GeometryDrawCapture.Scope#HAND}
 * when {@code renderItemInHand} invokes {@code renderAllFeatures}.
 */
@Mixin(FeatureRenderDispatcher.PreparedFrame.class)
public abstract class FeaturePreparedFrameMixin {
    @Unique
    private GeometryDrawCapture.Scope iridis$prevScope = GeometryDrawCapture.Scope.NONE;

    @Unique
    private void iridis$enterWorldScope(GeometryDrawCapture.Scope target) {
        GeometryDrawCapture cap = IridisShaderpackMod.geometryCapture();
        iridis$prevScope = cap.scope();
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (iridis$prevScope == GeometryDrawCapture.Scope.NONE
            && pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            cap.setScope(target);
        }
    }

    @Unique
    private void iridis$exitWorldScope() {
        IridisShaderpackMod.geometryCapture().setScope(iridis$prevScope);
    }

    @Inject(method = "executeSolid", at = @At("HEAD"))
    private void iridis$beginSolid(RenderPass pass, CallbackInfo ci) {
        iridis$enterWorldScope(GeometryDrawCapture.Scope.WORLD_OPAQUE);
    }

    @Inject(method = "executeSolid", at = @At("RETURN"))
    private void iridis$endSolid(RenderPass pass, CallbackInfo ci) {
        iridis$exitWorldScope();
    }

    @Inject(method = "executeTranslucent", at = @At("HEAD"))
    private void iridis$beginTranslucent(RenderPass pass, CallbackInfo ci) {
        iridis$enterWorldScope(GeometryDrawCapture.Scope.WORLD_TRANSLUCENT);
    }

    @Inject(method = "executeTranslucent", at = @At("RETURN"))
    private void iridis$endTranslucent(RenderPass pass, CallbackInfo ci) {
        iridis$exitWorldScope();
    }

    @Inject(method = "executeTranslucentAfterTerrain", at = @At("HEAD"))
    private void iridis$beginTranslucentAfter(RenderPass pass, CallbackInfo ci) {
        iridis$enterWorldScope(GeometryDrawCapture.Scope.WORLD_TRANSLUCENT);
    }

    @Inject(method = "executeTranslucentAfterTerrain", at = @At("RETURN"))
    private void iridis$endTranslucentAfter(RenderPass pass, CallbackInfo ci) {
        iridis$exitWorldScope();
    }

    @Inject(method = "executeSeeThrough", at = @At("HEAD"))
    private void iridis$beginSeeThrough(RenderPass pass, CallbackInfo ci) {
        iridis$enterWorldScope(GeometryDrawCapture.Scope.WORLD_TRANSLUCENT);
    }

    @Inject(method = "executeSeeThrough", at = @At("RETURN"))
    private void iridis$endSeeThrough(RenderPass pass, CallbackInfo ci) {
        iridis$exitWorldScope();
    }

    @Inject(method = "executeAlwaysOnTop", at = @At("HEAD"))
    private void iridis$beginAlwaysOnTop(RenderPass pass, CallbackInfo ci) {
        iridis$enterWorldScope(GeometryDrawCapture.Scope.WORLD_TRANSLUCENT);
    }

    @Inject(method = "executeAlwaysOnTop", at = @At("RETURN"))
    private void iridis$endAlwaysOnTop(RenderPass pass, CallbackInfo ci) {
        iridis$exitWorldScope();
    }

    @Inject(method = "executeOit", at = @At("HEAD"))
    private void iridis$beginOit(OitStage stage, RenderPass pass, CallbackInfo ci) {
        iridis$enterWorldScope(GeometryDrawCapture.Scope.WORLD_TRANSLUCENT);
    }

    @Inject(method = "executeOit", at = @At("RETURN"))
    private void iridis$endOit(OitStage stage, RenderPass pass, CallbackInfo ci) {
        iridis$exitWorldScope();
    }
}
