package dev.iridis.shaderpack.mixin;

import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes {@code maxIndicesRequired} for sequential quad index buffer sizing during Metal terrain replay. */
@Mixin(ChunkSectionsToRender.class)
public interface ChunkSectionsToRenderAccessor {
    @Accessor("maxIndicesRequired")
    int iridis$maxIndicesRequired();
}
