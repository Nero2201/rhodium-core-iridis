package dev.iridis.shaderpack.mixin;

import dev.iridis.shaderpack.IridisShaderpackMod;
import dev.iridis.shaderpack.gui.IridisShadersScreen;
import dev.iridis.shaderpack.runtime.IridisShaderpackConfig;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds an "Iridis Shaders & MetalFX..." entry directly at the top of Minecraft 26.4's Video
 * Settings screen for 1-click shaderpack switching, option editing, and MetalFX controls.
 */
@Mixin(VideoSettingsScreen.class)
public abstract class VideoSettingsScreenMixin extends OptionsSubScreen {
    protected VideoSettingsScreenMixin(Screen parent, Options options, Component title) {
        super(parent, options, title);
    }

    @Inject(method = "addOptions", at = @At("HEAD"))
    private void iridis$addShaderpackButton(CallbackInfo ci) {
        IridisShaderpackConfig cfg = IridisShaderpackMod.config();
        String active = (cfg != null && cfg.shadersEnabled() && !cfg.shaderPackName().isEmpty())
            ? cfg.shaderPackName().replace(".zip", "")
            : "OFF";
        String mfxTag = "";
        if (cfg != null && cfg.metalFxEnabled()) {
            String kind = cfg.metalFxMode() == IridisShaderpackConfig.MetalFxMode.TEMPORAL ? "Temporal" : "Spatial";
            String res = cfg.dynamicResolution()
                ? "Auto " + Math.round(cfg.targetFps()) + " FPS"
                : Math.round(cfg.renderScale() * 100) + "%";
            mfxTag = " · " + kind + " " + res;
        }
        String fgTag = (cfg != null && cfg.frameGeneration()) ? " · FG 2×" : "";
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        String apiTag = dev != null ? dev.metalVersionLabel() : "Metal";
        this.list.addHeader(Component.literal("§bIridis Shaders §8(Rhodium Core " + apiTag + ")"));
        this.list.addBig(Button.builder(
            Component.literal("Shaders & MetalFX... §7(" + active + mfxTag + fgTag + ")"),
            b -> Minecraft.getInstance().gui.setScreen(new IridisShadersScreen(this))
        ).build());
    }
}
