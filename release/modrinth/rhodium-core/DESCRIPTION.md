<!--
  Modrinth Listing Metadata (Copy into Modrinth Project Settings)
  ===============================================================
  Project Name: Rhodium Core
  Slug:         rhodium-core
  Summary:      Native Apple Metal 4.0 & Metal 3.2 rendering backend for Minecraft 26.4 on Apple Silicon — no OpenGL, Vulkan, or MoltenVK.
  Categories:   Optimization, Technology
  Environment:  Client-side only
  Loader:       Fabric
  MC Version:   26.4
  License:      Apache-2.0
  Icon:         release/modrinth/rhodium-core/icon.png (512x512)

  Recommended Gallery Images & Captions:
  1. screenshots/04_rhodium_core_standalone_f3_metal4.png
     "Standalone Rhodium Core running Vanilla Minecraft 26.4 on native Apple Metal 4.0 (Apple M4 Pro, MTLResidencySet & Pipeline Cache active)."
  2. screenshots/05_rhodium_core_settings_ui.png
     "Rhodium Core Settings — switch between Metal 4.0 and Metal 3.2, configure ProMotion 120 Hz pacing, Frames in Flight, F3 overlay, and pipeline cache."
  3. screenshots/01_complementary_metal4.png
     "Pair Rhodium Core with its companion mod Iridis for Iris/OptiFine shaderpacks, Metal4FX Temporal upscaling, and Hardware Frame Generation 2x."
-->

# Rhodium Core — Native Apple Metal 4.0 Backend for Minecraft

**Rhodium Core** replaces Minecraft 26.4's default MoltenVK/Vulkan translation path on macOS with a **100% native Apple Metal 4.0 & Metal 3.2 rendering backend** built specifically for **Apple Silicon (M1 / M2 / M3 / M4 series)**.

No OpenGL. No Vulkan. No MoltenVK translation layer. Direct Apple Silicon GPU execution via Java 25 Foreign Function & Memory (FFM) and a lightweight native Objective-C bridge (`librhodium_metal.dylib`).

> **Want Iris & OptiFine Shaderpacks?**
> Install our companion mod **[Iridis](https://modrinth.com/mod/iridis-shaders)** alongside Rhodium Core! Rhodium Core works completely standalone for maximum Vanilla Metal FPS, while Iridis builds directly on top of Rhodium Core to add GLSL → SPIR-V → MSL shaderpack support.

---

## Key Features

- **Native Apple Metal 4.0 Backend (macOS 26+):**
  - Uses `MTL4CommandQueue`, 6-slot reusable `MTL4CommandAllocator` / `MTL4CommandBuffer` ring buffers, `MTL4ArgumentTable`, `MTL4Compiler` (MSL 4.0), and coalesced `MTL4ComputeCommandEncoder` compute/blit passes.
  - **Split-Present Command Buffer + Lazy `CAMetalDrawable` Acquisition:** Commits world & HUD rendering immediately without `waitForDrawable:` stalls, isolating display presentation into a lightweight ~0.12 ms present pass for up to **+87% higher Metal 4.0 FPS** and **+118% higher 1%-Low FPS** on shader workloads.
  - **Fine-Grained TBDR Stage Barriers:** Allows Apple Silicon's Vertex/Tiler pipeline to overlap post-processing passes concurrently with the previous pass's Fragment stage.
  - Explicit **`MTLResidencySet`** allocation management integrated with `CAMetalLayer.residencySet`.
  - Automatic persistent **`MTL4Archive`** (`MTL4PipelineDataSetSerializer`) pipeline caching on disk (`rhodium-core-cache/`).
- **Seamless Metal 3.2 Compatibility Fallback (macOS 14 & 15):**
  - Automatically runs on Metal 3.2 (`MTLCommandQueue` + persistent `MTLBinaryArchive`) on macOS 14–15, or whenever selected in **Rhodium Core Settings**.
- **Apple Silicon Hardware Optimization:**
  - Zero-copy **Unified Memory Architecture (UMA)** buffer uploads and CPU-decoded multi-draw indirect terrain rendering.
  - **ProMotion 120 Hz Frame Pacing** (`presentAfterMinimumDuration:` quantized to display refresh granularity) plus background `CAMetalDrawable` prefetching for smooth frametimes and low input latency.
  - Native **Metal4FX / MetalFX** primitives (Spatial, Temporal, and macOS 26+ Hardware Frame Generation) exposed cleanly for companion rendering mods.
- **Built-In Settings UI & F3 Telemetry:**
  - Accessible directly from **Video Settings → Rhodium Core Settings…**.
  - Modern dark-glass interface with real floating dropdown menus, pill switches, live Apple Silicon hardware telemetry, and one-click shader cache management.
  - Live **F3 Debug Overlay** line showing Metal API version, GPU execution time, `MTLResidencySet` count, and pipeline cache status.

---

## Performance Highlights (Apple M4 Pro · 2560×1440 Retina)

Measured without debug layers on macOS 27.0 (`Apple M4 Pro`, `renderDistance=12`, `VSync=OFF`):

| Scenario | Baseline (`0.3.0` / MoltenVK) | Rhodium Core `0.4.1` (Metal 4.0) | GPU Frame Time |
|---|---|---|---|
| **Vanilla 26.4 (Unthrottled, 16 chunks)** | ~230 FPS (MoltenVK) | **~500+ FPS** (>2× faster) | **~2.6 ms** (2560×1440) |
| **Complementary Reimagined r5.10.1 (`CL=128`, Native 1440p)** | 62.2 FPS (`37.0` 1% low) | **116.2 FPS** (`80.7` 1% low · **+87%**) | **8.57 ms** |
| **Complementary Reimagined (Metal4FX Spatial 75%)** | — | **119.8 FPS** (`96.2` 1% low) | **7.63 ms** |
| **Bliss v2.1.2 LPV (Metal4FX Temporal 75%)** | 60.0 FPS (`37.5` 1% low) | **93.3 FPS** (`67.8` 1% low · **+56%**) | **10.82 ms** |
| **Solas Shader V3.10 VX (Metal4FX Temporal 75%)** | 61.0 FPS (`37.2` 1% low) | **99.1 FPS** (`69.3` 1% low · **+63%**) | **10.19 ms** |
| **Warm Pipeline Reload (`MTL4Archive`)** | Recompiles | **Instant cache hit** | — |

---

## Requirements

| Requirement | Minimum | Recommended |
|---|---|---|
| **Hardware** | Apple Silicon Mac (M1 or newer, `MTLGPUFamilyApple7+`) | Apple M3 / M4 / M4 Pro / M4 Max |
| **macOS** | macOS 14.0 Sonoma (Metal 3.2) | **macOS 26.0+ (Native Metal 4.0 & Metal4FX)** |
| **Minecraft** | Java Edition **26.4** | Java Edition **26.4** |
| **Mod Loader** | Fabric Loader `0.20.1+` | Latest Fabric Loader |
| **Java** | **ARM64 (aarch64) Java 25+** | Azul Zulu / Homebrew OpenJDK 25 ARM64 |

> **Important:** Make sure your launcher uses an **ARM64 (`aarch64`)** Java 25 runtime (not Rosetta x86_64).

---

## Installation

1. Install **Fabric Loader** for **Minecraft 26.4**.
2. Drop `rhodium-core-0.4.1+mc26.4.jar` into your `mods/` folder.
3. *(Optional)* Also drop `iridis-0.4.1+mc26.4.jar` into `mods/` if you want Iris/OptiFine shaderpacks.
4. Launch Minecraft! Rhodium Core automatically activates as Minecraft's graphics backend (`Metal 4.0 (Rhodium Core / Apple9)` on macOS 26+ or `Metal 3.2` on macOS 14–15).
5. Open **Options → Video Settings → Rhodium Core Settings…** to tune Metal API mode, ProMotion pacing, Frames in Flight, F3 telemetry, or clear the pipeline cache.

---

## Compatibility & FAQ

- **Is Rhodium Core compatible with Sodium or Iris?**
  No — Sodium and Iris target OpenGL/Vulkan, whereas Rhodium Core replaces the rendering backend directly with native Apple Metal. Use **[Iridis](https://modrinth.com/mod/iridis-shaders)** instead of Iris for shaderpacks.
- **Does Rhodium Core work on Intel Macs, Windows, or Linux?**
  No. Rhodium Core is engineered exclusively for **Apple Silicon Macs** (`arm64` + `MTLGPUFamilyApple7+`).
- **Can I switch back to Metal 3.2 on macOS 26+?**
  Yes! Go to **Video Settings → Rhodium Core Settings… → Metal API → Metal 3.2** and restart Minecraft.

---

## License

Clean-room implementation released under the **Apache License 2.0**.
