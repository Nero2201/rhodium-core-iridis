# Rhodium Core `0.4.1+mc26.4` — Official Rename to Rhodium Core

To avoid naming and Fabric mod-ID collisions with existing Minecraft optimization mods, the standalone native Apple Metal 4.0 / 3.2 backend is now officially **Rhodium Core** (`mod_id = "rhodium-core"`, package `dev.rhodium.*`, native bridge `librhodium_metal.dylib`).

## Changes

- **Mod ID & Package Migration:**
  - Fabric Mod ID updated to `rhodium-core` (`rhodium-core-0.4.1+mc26.4.jar`), Modrinth slug `rhodium-core`.
  - Java package moved cleanly to `dev.rhodium.*` and native Objective-C Apple Metal bridge renamed to `librhodium_metal.dylib`.
  - Configuration file updated to `config/rhodium-core.properties` and persistent shader/pipeline cache moved to `rhodium-core-cache/`.
  - Updated Video Settings button, Settings screen header, F3 System Specs overlay (`Rhodium Core: Metal 4.0 ...`), and English/German localization keys (`rhodium.*`).
- **Includes all `0.4.0` Apple Metal 4.0 120 FPS performance optimizations:**
  - Split-Present `MTL4CommandBuffer` + lazy `CAMetalDrawable` acquisition, 6-slot reusable command buffer & render-pass descriptor rings, coalesced blit encoder with RAW/WAW hazard tracking, fine-grained TBDR stage barriers, and zero-allocation FFM hot paths.

## Verification

- `0` Clang warnings, `0` Metal API/GPU validation errors under `MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1`.
- All 22 automated unit & Metal GPU smoke tests pass on both Metal 4.0 and Metal 3.2.
