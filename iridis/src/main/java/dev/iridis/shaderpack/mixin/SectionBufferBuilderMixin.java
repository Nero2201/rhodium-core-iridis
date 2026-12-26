package dev.iridis.shaderpack.mixin;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import dev.iridis.shaderpack.runtime.BlockIdContext;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Packs the current block/fluid's Iris {@code mc_Entity} ID and light emission into the unused
 * 8-byte tail ({@code packedData2.z / .w}) of each 32-byte face entry in MC 26.4's
 * {@code TerrainVertexBuffer}. Vanilla shaders ignore bytes 24..31, so there is zero overhead.
 */
@Mixin(SectionBufferBuilder.class)
public final class SectionBufferBuilderMixin {
    @Redirect(
        method = "addQuad(Lnet/minecraft/client/resources/model/geometry/BakedQuad;FFFIIJ)V",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;reserve(I)J")
    )
    private long iridis$reserveAndTagFace(ByteBufferBuilder instance, int bytes) {
        long ptr = instance.reserve(bytes);
        if (bytes >= 32) {
            MemoryUtil.memPutInt(ptr + 24L, BlockIdContext.currentBlockId());
            MemoryUtil.memPutInt(ptr + 28L, BlockIdContext.currentBlockEmission());
        }
        return ptr;
    }
}
