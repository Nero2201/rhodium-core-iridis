package dev.rhodium.mixin;

import com.mojang.renderpearl.api.device.GpuBackend;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalBackend;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prepends {@link MetalBackend} to Minecraft 26.4's backend selection order on Apple Silicon Macs,
 * falling back transparently to vanilla backends if disabled ({@code -Drhodium.disable=true}) or
 * running on unsupported hardware.
 */
@Mixin(PreferredGraphicsApi.class)
public final class PreferredGraphicsApiMixin {
    @Unique
    private static boolean rhodium$loggedUnsupported;

    @Inject(method = "getBackendsToTry", at = @At("RETURN"), cancellable = true)
    private void rhodium$prependMetalBackend(CallbackInfoReturnable<GpuBackend[]> cir) {
        if (Boolean.getBoolean("rhodium.disable") || Boolean.getBoolean("iridis.disable")) {
            return;
        }
        String reason = MetalBackend.unsupportedReason();
        if (reason != null) {
            if (!rhodium$loggedUnsupported) {
                rhodium$loggedUnsupported = true;
                RhodiumCoreMod.LOGGER.warn("Rhodium Core Metal backend skipped ({}); using vanilla RenderPearl backends", reason);
            }
            return;
        }
        GpuBackend[] vanilla = cir.getReturnValue();
        GpuBackend[] combined = new GpuBackend[vanilla.length + 1];
        combined[0] = new MetalBackend();
        System.arraycopy(vanilla, 0, combined, 1, vanilla.length);
        cir.setReturnValue(combined);
    }
}
