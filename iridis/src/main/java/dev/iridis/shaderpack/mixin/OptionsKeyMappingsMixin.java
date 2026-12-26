package dev.iridis.shaderpack.mixin;

import dev.iridis.shaderpack.IridisKeyBindings;
import java.util.Arrays;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Appends Iridis's Iris-compatible hotkeys ({@code O}, {@code K}, {@code R}) to Minecraft's
 * {@link Options#keyMappings} before {@code options.txt} loads so custom keybinds persist cleanly.
 */
@Mixin(Options.class)
public abstract class OptionsKeyMappingsMixin {
    @Shadow
    @Final
    @Mutable
    public KeyMapping[] keyMappings;

    @Inject(method = "load", at = @At("HEAD"))
    private void iridis$registerKeyMappings(CallbackInfo ci) {
        if (keyMappings == null) return;
        for (KeyMapping km : keyMappings) {
            if (km == IridisKeyBindings.OPEN_SHADERS) return;
        }
        int baseLen = keyMappings.length;
        KeyMapping[] merged = Arrays.copyOf(keyMappings, baseLen + IridisKeyBindings.ALL.length);
        System.arraycopy(IridisKeyBindings.ALL, 0, merged, baseLen, IridisKeyBindings.ALL.length);
        this.keyMappings = merged;
    }
}
