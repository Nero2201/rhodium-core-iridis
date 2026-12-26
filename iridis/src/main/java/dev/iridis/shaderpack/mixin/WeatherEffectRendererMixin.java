package dev.iridis.shaderpack.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.runtime.GeometryDrawCapture;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures rain and snow draws from {@link WeatherEffectRenderer} into {@code gbuffers_weather}.
 */
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    @Unique
    private GeometryDrawCapture.Scope iridis$prevWeatherScope = GeometryDrawCapture.Scope.NONE;

    @Inject(method = "render", at = @At("HEAD"))
    private void iridis$beginWeather(WeatherRenderState state, RenderPass pass, OitStage oitStage, CallbackInfo ci) {
        GeometryDrawCapture cap = IridisShaderpackMod.geometryCapture();
        iridis$prevWeatherScope = cap.scope();
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            cap.setScope(GeometryDrawCapture.Scope.WORLD_WEATHER);
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void iridis$endWeather(WeatherRenderState state, RenderPass pass, OitStage oitStage, CallbackInfo ci) {
        IridisShaderpackMod.geometryCapture().setScope(iridis$prevWeatherScope);
    }
}
