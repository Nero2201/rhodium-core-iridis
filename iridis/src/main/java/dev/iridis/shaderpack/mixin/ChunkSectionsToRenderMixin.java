package dev.iridis.shaderpack.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.runtime.ShaderPackPipeline;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla terrain chunk rendering ({@code OPAQUE} and {@code TRANSLUCENT}) into
 * Minecraft's {@code mainRenderTarget} while a full shaderpack terrain pipeline
 * ({@code gbuffers_terrain} / {@code gbuffers_water}) is active. Prevents static vanilla leaves,
 * foliage, leaf litter, and flat water from ghosting under waving shader geometry during entity
 * depth-overlay compositing and eliminates a redundant full-world terrain draw pass every frame.
 */
@Mixin(ChunkSectionsToRender.class)
public abstract class ChunkSectionsToRenderMixin {
    @Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
    private void iridis$skipVanillaTerrainDuringFullShaderpack(
        ChunkSectionLayerGroup group,
        RenderPass pass,
        GpuSampler sampler,
        GpuTextureView textureView,
        ChunkSectionsToRender.ImprovedFogTextures improvedFogTextures,
        boolean renderFog,
        boolean renderBlockOutlines,
        CallbackInfo ci
    ) {
        ShaderPackPipeline pipeline = IridisShaderpackMod.activePipeline();
        if (pipeline != null && !pipeline.hasFailed() && pipeline.hasTerrainPasses()) {
            ci.cancel();
        }
    }
}
