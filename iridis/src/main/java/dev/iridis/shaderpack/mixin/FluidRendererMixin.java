package dev.iridis.shaderpack.mixin;

import dev.iridis.shaderpack.runtime.BlockIdContext;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tracks the active fluid's Iris {@code block.properties} ID (water, lava) during chunk meshing. */
@Mixin(FluidRenderer.class)
public final class FluidRendererMixin {
    @Inject(method = "tesselate", at = @At("HEAD"))
    private void iridis$pushFluidId(
        BlockAndTintGetter level, BlockPos pos, FluidRenderer.Output output,
        BlockState blockState, FluidState fluidState, CallbackInfo ci
    ) {
        BlockIdContext.pushFluidState(fluidState);
    }

    @Inject(method = "tesselate", at = @At("RETURN"))
    private void iridis$popFluidId(
        BlockAndTintGetter level, BlockPos pos, FluidRenderer.Output output,
        BlockState blockState, FluidState fluidState, CallbackInfo ci
    ) {
        BlockIdContext.clear();
    }
}
