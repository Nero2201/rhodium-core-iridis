package dev.rhodium.mixin;

import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.gui.RhodiumSettingsScreen;
import dev.rhodium.gui.RhodiumUi;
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
 * Adds a "Rhodium Core Settings..." button at the top of Minecraft 26.4's Video Settings screen
 * so standalone Rhodium Core users have direct access to Metal 4/3.2, ProMotion pacing, and cache controls.
 */
@Mixin(VideoSettingsScreen.class)
public abstract class RhodiumVideoSettingsMixin extends OptionsSubScreen {
    protected RhodiumVideoSettingsMixin(Screen parent, Options options, Component title) {
        super(parent, options, title);
    }

    @Inject(method = "addOptions", at = @At("HEAD"))
    private void rhodium$addMetalSettingsButton(CallbackInfo ci) {
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        String apiTag = dev != null ? dev.metalVersionLabel() : "Apple Metal";
        String pacingTag = switch (RhodiumCoreMod.config().framePacingMode()) {
            case PROMOTION_AUTO -> "ProMotion";
            case VSYNC_STANDARD -> "VSync";
            case LOW_LATENCY -> "Low Latency";
        };
        this.list.addHeader(Component.literal("§bRhodium Core §8(" + apiTag + ")"));
        this.list.addBig(Button.builder(
            Component.literal(RhodiumUi.tr("rhodium.video.button", "Rhodium Core Settings...")
                + " §7(" + apiTag + " · " + pacingTag + ")"),
            b -> Minecraft.getInstance().gui.setScreen(new RhodiumSettingsScreen(this))
        ).build());
    }
}
