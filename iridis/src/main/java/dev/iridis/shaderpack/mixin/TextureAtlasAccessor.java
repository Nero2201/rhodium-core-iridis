package dev.iridis.shaderpack.mixin;

import java.util.Map;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link TextureAtlas#texturesByName} so {@link dev.iridis.shaderpack.runtime.PbrAtlasManager}
 * can stitch LabPBR / OldPBR {@code _n.png} normal and {@code _s.png} specular atlases matching the
 * exact sprite coordinates of Minecraft's live block atlas.
 */
@Mixin(TextureAtlas.class)
public interface TextureAtlasAccessor {
    @Accessor("texturesByName")
    Map<Identifier, TextureAtlasSprite> iridis$texturesByName();
}
