package dev.iridis.shaderpack.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.util.EnumMap;
import java.util.List;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes GPU-indirect chunk draw groups and instanced section metadata for native Metal Shadow/MRT replay. */
@Mixin(ChunkSectionsToRender.DrawIndirect.class)
public interface DrawIndirectAccessor {
    @Accessor("drawGroupsPerLayer")
    EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> iridis$drawGroupsPerLayer();

    @Accessor("chunkSectionInfos")
    GpuBufferSlice iridis$chunkSectionInfos();
}
