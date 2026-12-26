<!--
  Modrinth Listing Metadata (Copy into Modrinth Project Settings)
  ===============================================================
  Project Name: Iridis
  Slug:         iridis-shaders
  Summary:      Iris & OptiFine shaderpack loader for Apple Silicon on Rhodium Core Native Metal 4.0 — featuring Metal4FX Temporal upscaling, Frame Generation 2x, Compute/SSBO, and LabPBR.
  Categories:   Optimization, Graphics / Shaders (Decoration / Utility)
  Environment:  Client-side only
  Loader:       Fabric
  MC Version:   26.4
  Dependencies: Required -> Rhodium Core (>=0.4.1)
  License:      Apache-2.0
  Icon:         release/modrinth/iridis/icon.png (512x512)

  Recommended Gallery Images & Captions:
  1. screenshots/01_complementary_metal4.png
     "Complementary Reimagined r5.10.1 (COLORED_LIGHTING=128) running natively on Apple Metal 4.0 with Metal4FX Temporal upscaling and Frame Generation 2x."
  2. screenshots/02_bliss_lpv_metal4.png
     "Bliss v2.1.2 (LPV volumetric clouds & reflections) running on Iridis + Rhodium Core Metal 4.0 (2560x1440 Retina)."
  3. screenshots/03_solas_vx_metal4.png
     "Solas Shader V3.10 (VX lighting & water reflections) running natively on Apple Silicon Metal 4.0."
  4. screenshots/06_iridis_shaders_ui.png
     "Modern dark-translucent Iridis Shaders & MetalFX dashboard with floating dropdown menus, live GPU telemetry, and instant pack switching."
  5. screenshots/07_complementary_f3_metal4.png
     "Live F3 telemetry showing Metal 4.0, MTLResidencySet, Metal4FX Temporal upscaling, and Hardware Frame Generation 2x."
-->

# Iridis — Native Apple Metal Shaderpack Loader for Minecraft 26.4

**Iridis** brings **Iris & OptiFine shaderpacks** natively to **Apple Silicon** without OpenGL, Vulkan, or MoltenVK — built directly on top of **[Rhodium Core](https://modrinth.com/mod/rhodium-core)**'s native **Apple Metal 4.0 & Metal 3.2** backend.

Drop your favorite Iris/OptiFine `.zip` shaderpacks into `shaderpacks/`, press **`O`**, and experience real-time shadows, volumetric lighting, water reflections, Compute/SSBO floodfill lighting, **Apple MetalFX Temporal upscaling**, and **macOS 26+ Hardware Frame Generation 2×** directly on your Mac's GPU.

> **Required Dependency:** Iridis requires **[Rhodium Core](https://modrinth.com/mod/rhodium-core) `0.4.1+`** installed in your `mods/` folder.

---

## Key Features

- **Real-Time GLSL → SPIR-V → MSL 4.0 Compiler Pipeline:**
  - Compiles Iris & OptiFine shaderpacks directly to native Apple Silicon Metal shaders with multi-threaded parallel PSO compilation and persistent disk caching (`iridis-cache/spirv/` + Rhodium Core `MTL4Archive`).
  - Full multi-dimension support: **Overworld (`world0`)**, **Nether (`world-1`)**, and **The End (`world1`)**.
- **Next-Gen Iris Pipeline Features:**
  - Dynamic **Shadow Maps** (`shadowtex0/1`, `shadowcolor0/1`, entity & terrain shadow casting) and full MRT **G-Buffer** (`colortex0..15`), **Deferred**, **Composite**, and **Final** passes.
  - **Compute Shaders**, **1D / 2D / 3D Custom Storage Images (`imageLoad`/`imageStore`)**, **SSBOs (`bufferObject`)**, and **Custom Uniform Expressions** (`shaders.properties`).
  - **LabPBR / OldPBR** resource pack support (`_n.png` normal maps & `_s.png` specular/roughness mipmapped GPU atlases) with zero overhead on vanilla textures.
  - Includes a lightweight built-in shaderpack (**Iridis Enhanced**) out of the box.
- **Hardware Apple Metal4FX / MetalFX Upscaling:**
  - **MetalFX Temporal:** 16-phase Halton(2, 3) subpixel jitter, hardware motion vectors, depth, and reactive mask — crisp 4K / 5K output from 50%–85% internal resolution.
  - **MetalFX Spatial:** Ultra-fast (~0.4 ms) single-frame hardware upscaler.
  - **Auto Dynamic Resolution:** Automatically adapts render scale (50%–100%) to hold your target ProMotion framerate (60 / 90 / 120 / 144 FPS).
- **Hardware MetalFX Frame Generation 2× (`macOS 26+`):**
  - Powered by Apple's native **`MTL4FXFrameInterpolator` / `MTLFXFrameInterpolator`**.
  - **HUD-Safe `uiTexture` Decompositing:** Separates the 3D world from the 2D HUD so your crosshair, hotbar, chat, and F3 text stay **100% razor-sharp** at 2× display cadence!
- **Modern Dropdown UI & Iris-Style Hotkeys:**
  - Clean 2-column dark translucent dashboard with **real floating dropdown menus** (no click-cycling!) for MetalFX mode, Render Scale, Target FPS, Quality Profiles, and hierarchical shaderpack options.
  - Full English (`en_us`) and German (`de_de`) UI localization.
  - Standard hotkeys: **`O`** (Open Shader Menu), **`K`** (Toggle Shaders ON/OFF), **`R`** (Reload Active Shaderpack).

---

## Verified Shaderpacks & Apple M4 Pro Benchmarks (2560×1440 Retina · Metal 4.0)

Measured on **Apple M4 Pro** (macOS 27.0, `2560×1440` Retina, `renderDistance=12`, `VSync=OFF`, no debug layers, `0` skipped programs & `0` Metal validation errors):

| Shaderpack & Mode | Avg FPS | 1% Low FPS | GPU Time | Features Verified on Metal 4.0 |
|---|---:|---:|---:|---|
| **Complementary Reimagined r5.10.1** (`CL=128`, Native 1440p) | **116.2 FPS** *(peak 119.9)* | **80.7 FPS** | **8.57 ms** | 31 programs, Shadow, Compute, 3× Custom Storage Images |
| **Complementary Reimagined** (`CL=128`, Metal4FX Spatial 75%) | **119.8 FPS** | **96.2 FPS** | **7.63 ms** | 1080p → 1440p Hardware Metal4FX Spatial |
| **Complementary Reimagined** (`CL=128`, Metal4FX Temporal 75%) | **110.5 FPS** | **83.0 FPS** | **9.14 ms** | 1080p → 1440p Halton Temporal + Reactive Mask |
| **Complementary Reimagined** (Temporal 75% + FrameGen 2×) | **91.5 eff FPS** *(45.8 base)* | — | **12.57 ms** | Hardware `MTL4FXFrameInterpolator` + HUD-safe `uiTexture` |
| **Bliss v2.1.2 (LPV)** (Metal4FX Spatial 75%) | **118.8 FPS** | **90.2 FPS** | **8.31 ms** | 35 programs, Volumetric Clouds, LPV, Custom Uniforms |
| **Bliss v2.1.2 (LPV)** (Metal4FX Temporal 75%) | **93.3 FPS** | **67.8 FPS** | **10.82 ms** | 1080p → 1440p Hardware Metal4FX Temporal |
| **Solas Shader V3.10 (VX)** (Metal4FX Spatial 75%) | **98.7 FPS** | **75.5 FPS** | **10.21 ms** | 25 programs, VX Lighting, Compute, 3× Custom Storage Images |
| **Solas Shader V3.10 (VX)** (Metal4FX Temporal 75%) | **99.1 FPS** | **69.3 FPS** | **10.19 ms** | 1080p → 1440p Hardware Metal4FX Temporal |
| **Iridis Enhanced (Built-in)** | **120+ FPS** | — | **~3.5 ms** | 3 programs, instant zero-config Metal4FX |

*All 3 external packs are also verified across **Overworld**, **Nether**, and **The End** with **0 compile errors** and **0 Metal API validation errors**.*

---

## Installation

1. Install **Fabric Loader** for **Minecraft 26.4** on an **Apple Silicon Mac** with **ARM64 Java 25+**.
2. Place **both** JARs in your `mods/` folder:
   - `rhodium-core-0.4.1+mc26.4.jar` *(Required native Metal 4.0 / 3.2 backend)*
   - `iridis-0.4.1+mc26.4.jar` *(Shaderpack loader)*
3. Place any Iris/OptiFine `.zip` shaderpacks into your `shaderpacks/` folder (you can also click **Folder** inside the Iridis menu).
4. Press **`O`** in-game or open **Options → Video Settings → Shaders & MetalFX…** to select a pack, tweak options, and enable MetalFX Temporal / FrameGen 2×!

---

## Requirements & Compatibility

- **Required Mod:** [Rhodium Core](https://modrinth.com/mod/rhodium-core) `0.4.1+`
- **Hardware:** Apple Silicon Mac (`M1` or newer; `M3` / `M4 Pro` recommended for high-resolution shaders)
- **OS:** macOS 14.0+ (macOS 26.0+ recommended for **Metal 4.0** & **Hardware Frame Generation 2×**)
- **Incompatible with:** Sodium, Iris (replaced directly by Rhodium Core + Iridis; includes an embedded Iris API compatibility layer)

---

## License

Clean-room implementation released under the **Apache License 2.0**.
