<!--
  Modrinth Project Settings (Copy into Modrinth Dashboard)
  ========================================================
  Project Name:  Iridis
  URL Slug:      iridis-shaders   (Note: matches fabric.mod.json homepage/modmenu link!)
  Summary:       Iris & OptiFine shaderpack loader for Apple Silicon on Rhodium Core Metal 4.0 — with MetalFX Temporal/Spatial upscaling, Frame Generation 2x, Compute/SSBO, and LabPBR.
  Categories:    Optimization, Decoration (or Utility)
  Environment:   Client-side only
  Loader:        Fabric
  Game Version:  26.4
  Dependencies:  Required -> Rhodium Core (rhodium-core >= 0.5.0)
  License:       Apache-2.0
  Source URL:    https://github.com/Nero2201/rhodium-core-iridis
  Issues URL:    https://github.com/Nero2201/rhodium-core-iridis/issues
  Icon:          release/modrinth/iridis/icon.png (512x512)
  Upload JAR:    release/modrinth/jars/iridis-0.5.0+mc26.4.jar

  Gallery Uploads & Captions:
  1. release/modrinth/screenshots/08_iridis_rt_colored_lights.png
     "Iridis RT (Built-in Metal 4.0 Hardware Ray Tracing) — colored emissive area lights, ray-traced pillar shadows, mirror water reflections, and Apple MTL4FXTemporalDenoisedScaler."
  2. release/modrinth/screenshots/09_iridis_rt_stained_glass_reflections.png
     "Iridis RT (Daytime) — colored stained-glass sunlight transmission, Auto-PBR metallic/gem reflections, and ray-traced water."
  3. release/modrinth/screenshots/01_complementary_metal4.png
     "Complementary Reimagined r5.10.1 (COLORED_LIGHTING=128) running natively on Apple Metal 4.0 with MetalFX Temporal upscaling and Frame Generation 2x."
  4. release/modrinth/screenshots/02_bliss_lpv_metal4.png
     "Bliss v2.1.2 (LPV volumetric clouds & water reflections) running on Iridis + Rhodium Core Metal 4.0 (2560x1440 Retina)."
  5. release/modrinth/screenshots/03_solas_vx_metal4.png
     "Solas Shader V3.10 (VX lighting & compute custom images) running natively on Apple Silicon Metal 4.0."
  6. release/modrinth/screenshots/10_iridis_rt_menu.png
     "Iridis Shaders & MetalFX dashboard featuring built-in Iridis RT, floating dropdown menus, and live GPU telemetry."
  7. release/modrinth/screenshots/07_complementary_f3_metal4.png
     "Live F3 telemetry showing Metal 4.0, MTLResidencySet, MetalFX Temporal upscaling, and Hardware Frame Generation 2x."
-->

![Complementary Reimagined on Apple Metal 4.0](https://raw.githubusercontent.com/Nero2201/rhodium-core-iridis/main/release/modrinth/screenshots/01_complementary_metal4.png)

**Iridis** brings **Iris & OptiFine shaderpacks** natively to **Apple Silicon** without OpenGL, Vulkan, or MoltenVK — built on top of **[Rhodium Core](https://modrinth.com/mod/rhodium-core)**'s native Apple Metal 4.0 & Metal 3.2 backend.

Drop your `.zip` shaderpacks into `shaderpacks/`, press **`O`**, and run real-time shadows, volumetric lighting, water reflections, compute floodfill lighting, **Apple MetalFX upscaling**, and **macOS 26+ Hardware Frame Generation 2×** directly on your Mac's GPU.

> **Required Dependency:** Install **[Rhodium Core](https://modrinth.com/mod/rhodium-core) `0.5.0+`** alongside Iridis.

---

### Features

- **Built-In `Iridis RT` (Native Metal 4.0 Hardware Ray Tracing):**
  - Minecraft RTX-style hardware path tracing directly on Apple Silicon RT cores (`MTLAccelerationStructure` BLAS/TLAS + **`MTL4FXTemporalDenoisedScaler`**) — ready out of the box with zero external downloads.
  - Colored ray-traced block lights (torches, soul/sea lanterns, lava, redstone, froglights, amethyst, portals, held light), colored stained-glass sunlight transmission, 1-bounce colored GI, Auto-PBR metals/gems/rain puddles, true 360° reflections, Snell water refraction + caustics, and AgX filmic tonemapping.
- **Runtime GLSL → SPIR-V → MSL Compiler:**
  - Compiles Iris & OptiFine shaderpacks directly to Apple Silicon Metal shaders with multi-threaded PSO compilation and disk caching (`iridis-cache/` + Rhodium Core `MTL4Archive`).
  - Full **Overworld**, **Nether**, and **The End** dimension support.
- **Modern Shaderpack Pipeline:**
  - Dynamic shadow maps (`shadowtex0/1`, `shadowcolor0/1`), full MRT G-Buffers (`colortex0..15`), deferred, composite, and final passes.
  - **Compute shaders**, **SSBOs**, **1D / 2D / 3D custom storage images**, custom uniform expressions, and **LabPBR / OldPBR** resource packs (`_n.png` / `_s.png` mipmapped atlases).
  - Includes a lightweight built-in shaderpack (**Iridis Enhanced**).
- **Apple Silicon MetalFX Upscaling & Frame Generation:**
  - **MetalFX Spatial** (~0.4 ms single-frame upscaling) and **MetalFX Temporal** (Halton jitter + hardware motion vectors + reactive mask).
  - **Auto Dynamic Resolution** scaling between 50%–100% to hold 60 / 90 / 120 / 144 FPS.
  - **Hardware Frame Generation 2×** on macOS 26+ (`MTL4FXFrameInterpolator`) with native `uiTexture` separation so your crosshair, hotbar, chat, and F3 overlay stay completely sharp.
- **Dropdown UI & Hotkeys:**
  - Press **`O`** (open menu), **`K`** (toggle shaders on/off), or **`R`** (reload active pack). Full English & German UI.

![Iridis RT Colored Lights & Reflections](https://raw.githubusercontent.com/Nero2201/rhodium-core-iridis/main/release/modrinth/screenshots/08_iridis_rt_colored_lights.png)

![Iridis Shaders & MetalFX Menu](https://raw.githubusercontent.com/Nero2201/rhodium-core-iridis/main/release/modrinth/screenshots/10_iridis_rt_menu.png)

---

### Tested Shaderpacks & Benchmarks (Apple M4 Pro · 2560×1440 Retina)

Measured on macOS 27.0 (`renderDistance=12`, `VSync=OFF`, Metal 4.0):

| Shaderpack & Mode | Avg FPS | 1% Low | GPU Time |
| --- | ---: | ---: | ---: |
| **Complementary Reimagined r5.10.1** (`CL=128`, Native 1440p) | 116.2 FPS | 80.7 FPS | 8.57 ms |
| **Complementary Reimagined** (`CL=128`, MetalFX Spatial 75%) | 119.8 FPS | 96.2 FPS | 7.63 ms |
| **Complementary Reimagined** (`CL=128`, MetalFX Temporal 75%) | 110.5 FPS | 83.0 FPS | 9.14 ms |
| **Complementary Reimagined** (Temporal 75% + FrameGen 2×) | 91.5 eff FPS | — | 12.57 ms |
| **Bliss v2.1.2 (LPV)** (MetalFX Spatial 75%) | 118.8 FPS | 90.2 FPS | 8.31 ms |
| **Bliss v2.1.2 (LPV)** (MetalFX Temporal 75%) | 93.3 FPS | 67.8 FPS | 10.82 ms |
| **Solas Shader V3.10 (VX)** (MetalFX Temporal 75%) | 99.1 FPS | 69.3 FPS | 10.19 ms |
| **Iridis RT — Metal 4 Hardware Ray Tracing** (MFX Denoiser 67%) | 37.1 FPS | — | 23.11 ms |
| **Iridis RT — Metal 4 Hardware Ray Tracing** (MFX Denoiser 67% + FrameGen 2×) | 62.0 eff FPS | — | 27.55 ms |

*All three external packs are verified across Overworld, Nether, and The End. Found a pack that fails to compile or renders strangely? Open an [issue on GitHub](https://github.com/Nero2201/rhodium-core-iridis/issues) with your log and pack name!*

---

### Requirements & Compatibility

- **Required Mod:** [Rhodium Core](https://modrinth.com/mod/rhodium-core) `0.5.0+`
- **Hardware:** Apple Silicon Mac (M1 or newer; M3 / M4 Pro recommended for high-res shaders)
- **OS:** macOS 14.0+ (macOS 26.0+ recommended for Metal 4.0 & Frame Generation 2×)
- **Minecraft & Loader:** Minecraft **26.4**, Fabric Loader `0.20.1+`, ARM64 **Java 25+**
- **Incompatible with:** Sodium and Iris *(bundles a clean-room `iridis-iris-api` module for mods using Iris's public v0 API)*

---

### Source & License

Open source under **Apache-2.0**: [github.com/Nero2201/rhodium-core-iridis](https://github.com/Nero2201/rhodium-core-iridis)
