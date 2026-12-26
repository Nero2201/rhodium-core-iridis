package dev.rhodium.mixin;

import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.backend.MetalDevice;
import java.util.Locale;
import net.minecraft.client.gui.components.debug.DebugEntrySystemSpecs;
import net.minecraft.client.gui.components.debug.DebugGroups;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Appends live Apple Metal 4 / Metal 3.2 GPU telemetry (and optional companion shaderpack status
 * such as Iridis) to Minecraft 26.4's F3 System Specs section.
 */
@Mixin(DebugEntrySystemSpecs.class)
public abstract class DebugEntrySystemSpecsMixin {
    @Inject(method = "display", at = @At("TAIL"))
    private void rhodium$appendMetalTelemetry(
        DebugScreenDisplayer displayer,
        Level level,
        LevelChunk clientChunk,
        LevelChunk serverChunk,
        CallbackInfo ci
    ) {
        if (!RhodiumCoreMod.config().showF3Overlay()) return;
        MetalDevice dev = RhodiumCoreMod.activeDevice();
        if (dev == null) return;

        double gpuMs = dev.lastGpuTimeNs() / 1e6;
        String gpuPart = gpuMs > 0.05 ? String.format(Locale.ROOT, " | GPU %.2f ms", gpuMs) : "";
        String resPart = dev.hasResidencySet() ? (" | Res " + dev.residencyAllocationCount()) : "";
        String cachePart = dev.isBinaryArchiveLoaded() ? " | Cache ON" : "";
        displayer.addToGroup(
            DebugGroups.SYSTEM_SPECS,
            "Rhodium Core: " + dev.metalVersionLabel() + gpuPart + resPart + cachePart
        );

        for (var supplier : RhodiumCoreMod.f3StatusSuppliers()) {
            try {
                String extra = supplier.get();
                if (extra != null && !extra.isBlank()) {
                    displayer.addToGroup(DebugGroups.SYSTEM_SPECS, extra);
                }
            } catch (Throwable ignored) {}
        }
    }
}
