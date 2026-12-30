<!--
  Modrinth Project Settings (Copy into Modrinth Dashboard)
  ========================================================
  Project Name:  Rhodium Core
  URL Slug:      rhodium-core
  Summary:       Native Apple Metal 4.0 & Metal 3.2 rendering backend for Minecraft 26.4 on Apple Silicon — no OpenGL, Vulkan, or MoltenVK.
  Categories:    Optimization, Technology
  Environment:   Client-side only
  Loader:        Fabric
  Game Version:  26.4
  License:       Apache-2.0
  Source URL:    https://github.com/Nero2201/rhodium-core-iridis
  Issues URL:    https://github.com/Nero2201/rhodium-core-iridis/issues
  Icon:          release/modrinth/rhodium-core/icon.png (512x512)
  Upload JAR:    release/modrinth/jars/rhodium-core-0.5.0+mc26.4.jar

  Gallery Uploads & Captions:
  1. release/modrinth/screenshots/04_rhodium_core_standalone_f3_metal4.png
     "Rhodium Core running Vanilla Minecraft 26.4 on native Apple Metal 4.0 (Apple M4 Pro, MTLResidencySet & Pipeline Cache active)."
  2. release/modrinth/screenshots/05_rhodium_core_settings_ui.png
     "Rhodium Core Settings — switch between Metal 4.0 and Metal 3.2, tune ProMotion 120 Hz pacing, Frames in Flight, and pipeline cache."
  3. release/modrinth/screenshots/01_complementary_metal4.png
     "Pair Rhodium Core with Iridis for Iris/OptiFine shaderpacks, MetalFX Temporal upscaling, and Hardware Frame Generation 2x."
-->

![Rhodium Core Standalone on Metal 4.0](https://raw.githubusercontent.com/Nero2201/rhodium-core-iridis/main/release/modrinth/screenshots/04_rhodium_core_standalone_f3_metal4.png)

**Rhodium Core** replaces Minecraft 26.4's MoltenVK/Vulkan path on macOS with a **native Apple Metal 4.0 & Metal 3.2 rendering backend** built for **Apple Silicon (M1 / M2 / M3 / M4)**.

No OpenGL, no Vulkan, no MoltenVK translation layer — Minecraft renders straight through Apple Metal via Java 25 FFM and a lightweight Objective-C bridge (`librhodium_metal.dylib`).

> **Looking for Iris & OptiFine Shaderpacks?**
> Install **[Iridis](https://modrinth.com/mod/iridis-shaders)** alongside Rhodium Core! Rhodium Core runs completely standalone for maximum Vanilla FPS, while Iridis sits on top of it to load shaderpacks and add MetalFX upscaling + Frame Generation.

---

### What It Does

- **Native Metal 4.0 (macOS 26+) & Metal 3.2 (macOS 14–15):**
  - Uses `MTL4CommandQueue`, split-present command buffers with lazy `CAMetalDrawable` acquisition, coalesced blit/mipmap passes, explicit `MTLResidencySet` tracking, and persistent `MTL4Archive` / `MTLBinaryArchive` disk caching (`rhodium-core-cache/`).
  - Automatically falls back to **Metal 3.2** on macOS 14–15, or whenever you pick Metal 3.2 in settings.
- **Built for Apple Silicon:**
  - Zero-copy Unified Memory (UMA) buffer uploads and TBDR-friendly stage barriers.
  - Quantized **ProMotion 120 Hz** frame pacing to eliminate VSync beat stutter.
  - Exposes native **Hardware Ray Tracing (`MTLAccelerationStructure` BLAS/TLAS)**, **`MTL4FXTemporalDenoisedScaler`**, and **MetalFX Spatial / Temporal / Frame Generation 2×** primitives for companion mods like **Iridis & Iridis RT**.
- **In-Game Settings & F3 Telemetry:**
  - Open **Options → Video Settings → Rhodium Core Settings…** to switch Metal API mode, frame pacing, Frames in Flight, F3 overlay, or clear the pipeline cache.

![Rhodium Core Settings UI](https://raw.githubusercontent.com/Nero2201/rhodium-core-iridis/main/release/modrinth/screenshots/05_rhodium_core_settings_ui.png)

---

### Performance (Apple M4 Pro · 2560×1440 Retina)

Measured on macOS 27.0 (`renderDistance=12`, `VSync=OFF`):

| Setup | Avg FPS | 1% Low | GPU Time |
| --- | ---: | ---: | ---: |
| **Vanilla 26.4 (Unthrottled, 16 chunks)** | ~500+ FPS *(vs ~230 FPS MoltenVK)* | — | ~2.6 ms |
| **Complementary Reimagined r5.10.1** *(+ Iridis, Native 1440p)* | 116.2 FPS | 80.7 FPS | 8.57 ms |
| **Complementary Reimagined** *(+ Iridis, MetalFX Spatial 75%)* | 119.8 FPS | 96.2 FPS | 7.63 ms |
| **Bliss v2.1.2 LPV** *(+ Iridis, MetalFX Temporal 75%)* | 93.3 FPS | 67.8 FPS | 10.82 ms |
| **Solas Shader V3.10 VX** *(+ Iridis, MetalFX Temporal 75%)* | 99.1 FPS | 69.3 FPS | 10.19 ms |

---

### Requirements & Compatibility

- **Mac:** Apple Silicon (M1 or newer) — Intel Macs, Windows, and Linux are not supported.
- **macOS:** macOS 14.0+ (Metal 3.2) · **macOS 26.0+ recommended** (Metal 4.0 & Metal4FX).
- **Minecraft & Loader:** Minecraft **26.4** with **Fabric Loader 0.20.1+**.
- **Java:** Native **ARM64 (`aarch64`) Java 25+** *(make sure your launcher isn't using x86_64 Rosetta Java)*.
- **Sodium / Iris:** Not compatible — Rhodium Core replaces the renderer directly. Use **[Iridis](https://modrinth.com/mod/iridis-shaders)** for shaderpacks.

---

### Source & License

Open source under **Apache-2.0**: [github.com/Nero2201/rhodium-core-iridis](https://github.com/Nero2201/rhodium-core-iridis)
