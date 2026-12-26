# Rhodium Core 0.3.0 — Native Apple Metal 4.0 Release

### Highlights
- **Native Apple Metal 4.0 Backend (`macOS 26+`):**
  - Full Metal 4 execution path using `MTL4CommandQueue`, `MTL4CommandAllocator` ring, `MTL4CommandBuffer`, `MTL4ArgumentTable` (vertex, fragment, compute + per-frame inline-bytes bump ring), `MTL4RenderCommandEncoder`, and unified `MTL4ComputeCommandEncoder` for compute & blit operations.
  - Hardware **`MTLResidencySet`** tracking with automatic allocation registration/removal and `CAMetalLayer.residencySet` integration.
  - Native **`MTL4Compiler`** (MSL 4.0) with **`MTL4PipelineDataSetSerializer`** and persistent **`MTL4Archive`** caching (`metal4-pipelines-apple<N>.metallib`), protected by a read-write concurrency lock for safe multi-threaded shader compilation alongside background archive flushes.
  - Native **`MTL4FXSpatialScaler`**, **`MTL4FXTemporalScaler`**, and **`MTL4FXFrameInterpolator`** (with `uiTextureComposited` HUD separation) support.
  - Seamless runtime fallback to **Metal 3.2** on macOS 14–15 or via configuration.
- **Standalone Settings UI & Configuration (`config/rhodium-core.properties`):**
  - Added **Video Settings → Rhodium Core Settings…** featuring a dark-translucent Apple Silicon dashboard with floating dropdown menus and pill toggles.
  - Configurable **Metal API** (`Auto` / `Metal 4.0` / `Metal 3.2`), **Frame Pacing** (`ProMotion Auto` / `Standard VSync` / `Low Latency`), **Frames in Flight** (`1` / `2` / `3`), **F3 Metal Overlay**, **Pipeline Cache**, and one-click **Clear Pipeline Cache**.
- **F3 System Specs Integration:**
  - Displays live Metal API version, accurate GPU execution time (including multi-submit Frame Generation frames), active `MTLResidencySet` allocation count, and binary archive cache state, plus an extensible status hook for companion mods like **Iridis**.
- **Localization & Mod Metadata:**
  - Full English (`en_us`) and German (`de_de`) UI translations and custom 512×512 Rhodium Core mod icon.
- **Verification:**
  - Verified on Apple M4 Pro (macOS 27.0) with **0 Metal API validation errors** and **0 GPU shader validation errors** under `MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1` across both Metal 4.0 and Metal 3.2 paths.
