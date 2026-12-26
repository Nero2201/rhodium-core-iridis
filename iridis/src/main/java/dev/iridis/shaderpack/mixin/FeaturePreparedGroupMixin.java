package dev.iridis.shaderpack.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.iridis.shaderpack.IridisShaderpackMod;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRendererMap;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Publishes the active {@link FeatureRendererType} name (e.g. {@code quad_particle},
 * {@code block_model}, {@code shadow}, {@code model}, {@code item}) so {@code GeometryDrawCapture}
 * routes every draw to the exact Iris/OptiFine G-buffer stage.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedGroup")
public abstract class FeaturePreparedGroupMixin {
    @Shadow
    @Final
    private FeatureRendererType<?> featureType;

    @Inject(method = "execute", at = @At("HEAD"))
    private void iridis$beginFeatureGroup(
        FeatureFrameContext context,
        OitStage oitStage,
        RenderPass pass,
        FeatureRendererMap renderers,
        List<SubmitNode> allSubmits,
        CallbackInfo ci
    ) {
        IridisShaderpackMod.geometryCapture().setActiveFeatureType(featureType != null ? featureType.name() : "");
    }

    @Inject(method = "execute", at = @At("RETURN"))
    private void iridis$endFeatureGroup(
        FeatureFrameContext context,
        OitStage oitStage,
        RenderPass pass,
        FeatureRendererMap renderers,
        List<SubmitNode> allSubmits,
        CallbackInfo ci
    ) {
        IridisShaderpackMod.geometryCapture().setActiveFeatureType("");
    }
}
