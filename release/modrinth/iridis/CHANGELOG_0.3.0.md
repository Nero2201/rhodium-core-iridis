# Iridis 0.3.0 — Metal 4.0 Ready, F3 Telemetry & Localization

### Highlights
- **Native Apple Metal 4.0 & Metal4FX Support (via Rhodium Core):**
  - Runs all Iris/OptiFine shaderpacks directly on Rhodium Core's **Metal 4.0** pipeline (`MTL4CommandQueue`, `MTL4Compiler`, `MTL4Archive`, `MTLResidencySet`, and `MTL4FX` Spatial / Temporal / FrameGen).
  - Verified with **0 warnings/skipped programs** and **0 Metal API validation errors** across **Complementary Reimagined r5.10.1 (`COLORED_LIGHTING=128`)**, **Bliss v2.1.2 (LPV)**, and **Solas Shader V3.10 (VX)**.
- **Dynamic Metal 4.0 UI & Full Localization:**
  - Header badge dynamically displays **`Rhodium Core Metal 4.0`** (emerald) or **`Rhodium Core Metal 3.2`** depending on the active backend.
  - Full **English (`en_us`)** and **German (`de_de`)** localization across `IridisShadersScreen`, `IridisShaderOptionsScreen`, and dropdown menus.
- **F3 Debug Overlay Integration:**
  - Hooks cleanly into Rhodium Core's F3 telemetry to show active shaderpack, MetalFX mode, and FrameGen 2× status directly inside Minecraft's F3 System Specs panel.
- **Modrinth Release Polish:**
  - Added custom 512×512 Iridis prism icon and ModMenu / Modrinth metadata in `fabric.mod.json`.
- **Includes all `0.2.0-beta.1` features:**
  - Hardware `uiTexture` HUD-safe Frame Generation 2×, 16-phase Halton(2, 3) MetalFX Temporal jitter, LabPBR/OldPBR `_n`/`_s` mipmapped GPU atlases, and modern 2-column floating dropdown UI.
