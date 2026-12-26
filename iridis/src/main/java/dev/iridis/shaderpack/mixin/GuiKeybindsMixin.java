package dev.iridis.shaderpack.mixin;

import dev.iridis.shaderpack.IridisKeyBindings;
import dev.iridis.shaderpack.IridisShaderpackMod;
import net.minecraft.client.gui.Gui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Handles Iridis shaderpack hotkeys ({@code O} open screen, {@code K} toggle shaders, {@code R}
 * hot-reload shaderpack) inside Minecraft 26.4's standard {@link Gui#handleKeybinds()} loop.
 */
@Mixin(Gui.class)
public abstract class GuiKeybindsMixin {
    @Inject(method = "handleKeybinds", at = @At("TAIL"))
    private void iridis$handleShaderKeybinds(CallbackInfo ci) {
        while (IridisKeyBindings.OPEN_SHADERS.consumeClick()) {
            IridisShaderpackMod.openShadersScreen();
        }
        while (IridisKeyBindings.TOGGLE_SHADERS.consumeClick()) {
            IridisShaderpackMod.toggleShadersWithToast();
        }
        while (IridisKeyBindings.RELOAD_SHADERS.consumeClick()) {
            IridisShaderpackMod.reloadActivePackWithToast();
        }
    }
}
