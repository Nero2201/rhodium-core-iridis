package dev.iridis.shaderpack.runtime;

import com.mojang.renderpearl.api.GpuFormat;
import dev.iridis.shaderpack.mixin.TextureAtlasAccessor;
import dev.rhodium.backend.MetalCommandEncoder;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalTexture;
import dev.rhodium.nativebridge.MetalConst;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Map;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds and caches mipmapped LabPBR / OldPBR {@code normals} ({@code *_n.png}) and
 * {@code specular} ({@code *_s.png}) GPU atlases matching Minecraft 26.4's live block
 * {@link TextureAtlas}.
 *
 * <p>Zero-overhead fast path: when the active resource packs contain no {@code *_n.png} or
 * {@code *_s.png} textures (e.g. vanilla textures), no GPU textures are allocated and callers
 * bind the lightweight 1x1 default textures instead.
 */
public final class PbrAtlasManager implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("Iridis/PBR");

    private long cachedAtlasHandle;
    private int cachedAtlasW;
    private int cachedAtlasH;
    private int cachedSpriteCount;
    private MetalTexture normalAtlasTex;
    private MetalTexture specularAtlasTex;
    private int normalSpriteCount;
    private int specularSpriteCount;

    public record Handles(long normalTexHandle, long specularTexHandle, int normalCount, int specularCount) {
        public static final Handles NONE = new Handles(0L, 0L, 0, 0);
    }

    public Handles resolveForBlocksAtlas(
        MetalDevice device,
        TextureAtlas blocksAtlas,
        long blocksAtlasHandle,
        int atlasW,
        int atlasH
    ) {
        if (device == null || blocksAtlas == null || blocksAtlasHandle == 0L || atlasW <= 0 || atlasH <= 0) {
            return Handles.NONE;
        }
        Map<Identifier, TextureAtlasSprite> sprites = ((TextureAtlasAccessor) blocksAtlas).iridis$texturesByName();
        if (sprites == null || sprites.isEmpty()) {
            return Handles.NONE;
        }
        if (blocksAtlasHandle == cachedAtlasHandle && atlasW == cachedAtlasW
            && atlasH == cachedAtlasH && sprites.size() == cachedSpriteCount) {
            return new Handles(
                normalAtlasTex != null && !normalAtlasTex.isClosed() ? normalAtlasTex.handle() : 0L,
                specularAtlasTex != null && !specularAtlasTex.isClosed() ? specularAtlasTex.handle() : 0L,
                normalSpriteCount,
                specularSpriteCount
            );
        }

        // Atlas was created or reloaded (resource pack change) — rebuild lazily once.
        releaseTextures();
        cachedAtlasHandle = blocksAtlasHandle;
        cachedAtlasW = atlasW;
        cachedAtlasH = atlasH;
        cachedSpriteCount = sprites.size();

        Minecraft mc = Minecraft.getInstance();
        ResourceManager rm = mc != null ? mc.getResourceManager() : null;
        if (rm == null) {
            return Handles.NONE;
        }

        long t0 = System.nanoTime();
        int[] nCount = { 0 };
        int[] sCount = { 0 };
        ByteBuffer normalBuf = null;
        ByteBuffer specularBuf = null;

        try {
            for (var entry : sprites.entrySet()) {
                Identifier spriteId = entry.getKey();
                TextureAtlasSprite sprite = entry.getValue();
                if (sprite == null || sprite.contents() == null) continue;
                int sx = sprite.getX();
                int sy = sprite.getY();
                int sw = sprite.contents().width();
                int sh = sprite.contents().height();
                if (sw <= 0 || sh <= 0 || sx < 0 || sy < 0 || sx + sw > atlasW || sy + sh > atlasH) continue;

                Identifier nId = Identifier.fromNamespaceAndPath(
                    spriteId.getNamespace(), "textures/" + spriteId.getPath() + "_n.png"
                );
                Optional<Resource> nRes = rm.getResource(nId);
                if (nRes.isPresent()) {
                    if (normalBuf == null) {
                        normalBuf = allocateFilledRgba(atlasW, atlasH, (byte) 128, (byte) 128, (byte) 255, (byte) 255);
                    }
                    if (decodeAndBlitSprite(nRes.get(), normalBuf, atlasW, atlasH, sx, sy, sw, sh)) {
                        nCount[0]++;
                    }
                }

                Identifier sId = Identifier.fromNamespaceAndPath(
                    spriteId.getNamespace(), "textures/" + spriteId.getPath() + "_s.png"
                );
                Optional<Resource> sRes = rm.getResource(sId);
                if (sRes.isPresent()) {
                    if (specularBuf == null) {
                        specularBuf = allocateFilledRgba(atlasW, atlasH, (byte) 0, (byte) 0, (byte) 0, (byte) 0);
                    }
                    if (decodeAndBlitSprite(sRes.get(), specularBuf, atlasW, atlasH, sx, sy, sw, sh)) {
                        sCount[0]++;
                    }
                }
            }

            int mips = Math.max(1, Math.min(5, 32 - Integer.numberOfLeadingZeros(Math.max(atlasW, atlasH))));
            MetalCommandEncoder enc = device.encoder();
            if (normalBuf != null && nCount[0] > 0) {
                normalAtlasTex = uploadAtlas(device, enc, "iridis_pbr_normals", normalBuf, atlasW, atlasH, mips);
                normalSpriteCount = nCount[0];
            }
            if (specularBuf != null && sCount[0] > 0) {
                specularAtlasTex = uploadAtlas(device, enc, "iridis_pbr_specular", specularBuf, atlasW, atlasH, mips);
                specularSpriteCount = sCount[0];
            }
            if (normalSpriteCount > 0 || specularSpriteCount > 0) {
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                LOGGER.info(
                    "Built LabPBR atlases ({}x{}, {} mips) in {} ms: {} normal maps, {} specular maps",
                    atlasW, atlasH, mips, ms, normalSpriteCount, specularSpriteCount
                );
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to build LabPBR atlases; falling back to defaults: {}", t.getMessage());
            releaseTextures();
        } finally {
            if (normalBuf != null) MemoryUtil.memFree(normalBuf);
            if (specularBuf != null) MemoryUtil.memFree(specularBuf);
        }

        return new Handles(
            normalAtlasTex != null ? normalAtlasTex.handle() : 0L,
            specularAtlasTex != null ? specularAtlasTex.handle() : 0L,
            normalSpriteCount,
            specularSpriteCount
        );
    }

    private static MetalTexture uploadAtlas(
        MetalDevice device, MetalCommandEncoder enc, String label, ByteBuffer rgba, int w, int h, int mips
    ) {
        MetalTexture tex = device.createExtendedTexture(
            label, GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, mips,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
        );
        rgba.position(0);
        enc.writeToTexture(tex, rgba, 0, 0, 0, 0, w, h);
        if (mips > 1) {
            enc.generateMipmaps(tex);
        }
        return tex;
    }

    private static ByteBuffer allocateFilledRgba(int w, int h, byte r, byte g, byte b, byte a) {
        int pixels = w * h;
        ByteBuffer buf = MemoryUtil.memAlloc(pixels * 4);
        int packed = (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24);
        long addr = MemoryUtil.memAddress(buf);
        for (int i = 0; i < pixels; i++) {
            MemoryUtil.memPutInt(addr + (long) i * 4L, packed);
        }
        return buf;
    }

    private static boolean decodeAndBlitSprite(
        Resource res, ByteBuffer atlasRgba, int atlasW, int atlasH, int dstX, int dstY, int dstW, int dstH
    ) {
        byte[] bytes;
        try (InputStream in = res.open()) {
            bytes = in.readAllBytes();
        } catch (Exception e) {
            return false;
        }
        if (bytes.length == 0) return false;

        ByteBuffer encoded = MemoryUtil.memAlloc(bytes.length);
        ByteBuffer decoded = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            encoded.put(bytes).flip();
            IntBuffer wBuf = stack.mallocInt(1);
            IntBuffer hBuf = stack.mallocInt(1);
            IntBuffer compBuf = stack.mallocInt(1);
            STBImage.stbi_set_flip_vertically_on_load(false);
            decoded = STBImage.stbi_load_from_memory(encoded, wBuf, hBuf, compBuf, 4);
            if (decoded == null) return false;
            int srcW = wBuf.get(0);
            int srcH = hBuf.get(0);
            if (srcW <= 0 || srcH <= 0) return false;
            // Animated vertical strips (e.g. 16x512): sample the first square frame cleanly.
            int frameH = (srcH > srcW && (srcH % srcW) == 0 && dstH == dstW) ? srcW : srcH;

            long srcAddr = MemoryUtil.memAddress(decoded);
            long dstAddr = MemoryUtil.memAddress(atlasRgba);
            for (int y = 0; y < dstH; y++) {
                int sy = Math.min(frameH - 1, (y * frameH) / dstH);
                long srcRow = srcAddr + (long) sy * srcW * 4L;
                long dstRow = dstAddr + ((long) (dstY + y) * atlasW + dstX) * 4L;
                for (int x = 0; x < dstW; x++) {
                    int sx = Math.min(srcW - 1, (x * srcW) / dstW);
                    int rgba = MemoryUtil.memGetInt(srcRow + (long) sx * 4L);
                    MemoryUtil.memPutInt(dstRow + (long) x * 4L, rgba);
                }
            }
            return true;
        } finally {
            if (decoded != null) STBImage.stbi_image_free(decoded);
            MemoryUtil.memFree(encoded);
        }
    }

    public int activeNormalCount() { return normalSpriteCount; }
    public int activeSpecularCount() { return specularSpriteCount; }

    private void releaseTextures() {
        if (normalAtlasTex != null) { normalAtlasTex.close(); normalAtlasTex = null; }
        if (specularAtlasTex != null) { specularAtlasTex.close(); specularAtlasTex = null; }
        normalSpriteCount = 0;
        specularSpriteCount = 0;
    }

    @Override
    public void close() {
        releaseTextures();
        cachedAtlasHandle = 0L;
    }
}
