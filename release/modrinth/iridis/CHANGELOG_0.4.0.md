# Iridis `0.4.0+mc26.4` — 120 FPS Shaderpack Performance & Apple Silicon TBDR Release

Requires **Rhodium Core `0.4.0+`**. Paired with Rhodium Core's Metal 4.0 Split-Present & Coalesced Blit engine, Iridis `0.4.0` optimizes shaderpack CPU encoding, Apple Silicon hardware lossless framebuffer compression (DCC), and TBDR stage overlap for **93–120 FPS** across heavy Iris/OptiFine shaderpacks at **2560×1440 Retina**.

## Highlights

- **Per-Target Apple Silicon Hardware DCC Preservation:**
  - Replaced global `MTLTextureUsageShaderWrite` with a per-attachment `colortexStorageMask` so only specific `colortex*` buffers bound as `colorimg*` storage images opt out of hardware lossless framebuffer compression (DCC).
- **TBDR Vertex/Fragment Overlap Hints (`passBeginEx`):**
  - Automatically detects at compile time whether each fullscreen pass (`prepare*`, `deferred*`, `composite*`, `final`) reads GPU-written textures/SSBOs in its vertex shader, allowing Apple Silicon's Vertex/Tiler hardware to overlap non-vertex-sampling passes with the previous pass's Fragment stage.
- **Pre-Resolved Sampler Tables & Single-Call Native Batch Binding:**
  - Compiles every pass's sampler metadata into a flat `ResolvedSampler[]` table once at pack load — eliminating per-frame string comparisons, `switch(name)` dispatch, and `parseColortexIndex()` parsing across ~300 bindings/frame.
  - Binds each pass's UBO, textures, and samplers in a single `MetalNative.passBindBatch` FFM call.
- **Entity, Shadow-Entity & Shadow-Batch Hot-Path Cleanup:**
  - Deduplicated per-draw pipeline state, SSBO bindings, and pass-constant textures/samplers in `runGenericGeometryDraws` and `drawShadowEntitiesInsidePass` (static resources bind once per pass instead of per entity draw).
  - Eliminated per-frame bucket/map allocations in `ShadowTerrainBatchBuilder` and vectorized `FrameUniforms.packInto` zero-initialization via `MemoryUtil.memSet`.

## Measured Apple M4 Pro Performance (2560×1440 Retina · Metal 4.0)

| Shaderpack & Mode | `0.3.0` | `0.4.0` | 1% Low (`0.4.0`) | GPU Time |
|---|---:|---:|---:|---:|
| **Complementary Reimagined r5.10.1 (`CL=128`, Native 1440p)** | 62.2 FPS | **116.2 FPS** *(+86.8%)* | **80.7 FPS** | **8.57 ms** |
| **Complementary Reimagined (Metal4FX Spatial 75%)** | — | **119.8 FPS** | **96.2 FPS** | **7.63 ms** |
| **Complementary Reimagined (Metal4FX Temporal 75%)** | 62.7 FPS | **110.5 FPS** *(+76.2%)* | **83.0 FPS** | **9.14 ms** |
| **Complementary Reimagined (Temporal 75% + FG 2×)** | 60.2 eff FPS | **91.5 eff FPS** *(+52.2%)* | — | **12.57 ms** |
| **Bliss v2.1.2 LPV (Metal4FX Spatial 75%)** | — | **118.8 FPS** | **90.2 FPS** | **8.31 ms** |
| **Bliss v2.1.2 LPV (Metal4FX Temporal 75%)** | 60.0 FPS | **93.3 FPS** *(+55.5%)* | **67.8 FPS** | **10.82 ms** |
| **Solas Shader V3.10 VX (Metal4FX Spatial 75%)** | — | **98.7 FPS** | **75.5 FPS** | **10.21 ms** |
| **Solas Shader V3.10 VX (Metal4FX Temporal 75%)** | 61.0 FPS | **99.1 FPS** *(+62.5%)* | **69.3 FPS** | **10.19 ms** |

## Verification

- Verified live under `MTL_DEBUG_LAYER=1` with **0 Metal validation errors** and visually verified 2560×1440 screenshots across Complementary Reimagined (+ FrameGen 2×), Bliss v2.1.2, and Solas V3.10.
- All 22 automated tests pass under `MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1`.
