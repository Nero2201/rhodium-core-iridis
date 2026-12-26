package dev.iridis.shaderpack.mixin;

import dev.iridis.shaderpack.runtime.BlockIdContext;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tracks the active block's Iris {@code block.properties} ID during chunk section meshing. */
@Mixin(ModelBlockRenderer.class)
public final class ModelBlockRendererMixin {
    @Inject(method = "tesselateBlock", at = @At("HEAD"))
    private void iridis$pushBlockId(
        BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter level, BlockPos pos,
        BlockState state, BlockStateModel model, long seed, CallbackInfo ci
    ) {
        BlockIdContext.pushBlockState(state);
    }

    @Inject(method = "tesselateBlock", at = @At("RETURN"))
    private void iridis$popBlockId(
        BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter level, BlockPos pos,
        BlockState state, BlockStateModel model, long seed, CallbackInfo ci
    ) {
        BlockIdContext.clear();
    }
}
