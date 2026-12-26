# Rhodium Core `0.4.0+mc26.4` — Apple Metal 4.0 120 FPS Performance Release

This release delivers a major **+52% to +87% FPS** and **+81% to +121% 1%-Low FPS** jump on Apple Metal 4.0 by eliminating drawable presentation stalls, coalescing blits, introducing fine-grained TBDR stage barriers, and removing per-pass native allocation churn.

## Highlights

- **Split-Present Metal 4.0 Submission (`worldCb4` + `presentCb4`):**
  - Main world/HUD rendering now commits immediately to `MTL4CommandQueue` without waiting on `waitForDrawable:`, allowing Apple Silicon GPUs to execute shadow, terrain, deferred, and composite passes at full overlap.
  - Presentation is isolated into a dedicated lightweight ~0.12 ms `MTL4CommandBuffer` with its own 6-slot allocator and fragment argument table ring.
- **Lazy `CAMetalDrawable` Acquisition:**
  - Defers `[CAMetalLayer nextDrawable]` until `blitFromTexture()` right before submission, cutting drawable hold time from ~12 ms to <0.5 ms and eliminating drawable-pool starvation (acquire wait dropped from `11.8 ms` to `0.02–0.25 ms` under GPU-bound shader loads).
- **Coalesced Blit Encoder & Fine-Grained Metal 4 Barriers:**
  - Back-to-back buffer/texture copies, fills, and mipmap generations now share a single `MTL4ComputeCommandEncoder` with automatic intra-pass RAW/WAW hazard tracking.
  - Deferred `MTLStageVertex` consumer barriers (`rhodium_pass_begin_ex(..., vertex_reads_gpu)`) allow Apple Silicon TBDR Vertex/Tiler work of fullscreen passes to overlap concurrently with the previous pass's Fragment stage.
- **Zero-Allocation FFM & Native Hot-Path Acceleration:**
  - Replaced per-pass `Arena.ofConfined()` allocations in `MetalNative.passBegin` with reusable `ThreadLocal` off-heap scratch buffers.
  - Added single-call `rhodium_pass_bind_batch`, `rhodium_pass_multi_draw`, and `rhodium_pass_multi_draw_indexed`, plus hoisted `gpuAddress`/`length` and cached ObjC `IMP` dispatch in `rhodium_pass_draw_indexed_indirect`.
  - Reusable per-slot `MTL4CommandBuffer` and `MTL4RenderPassDescriptor` objects across the 6-slot ring, plus redundant `setPipeline` / viewport deduplication in `MetalRenderPass`.
  - Built-in zero-overhead benchmark telemetry flag (`-Drhodium.bench=true`) reporting Avg FPS, 1%-Low FPS, P50/P99 frametimes, GPU time, and drawable acquire latency.

## Measured Gains (Apple M4 Pro · 2560×1440 Retina · Metal 4.0)

| Benchmark (`renderDistance=12`, `VSync=OFF`) | `0.3.0` | `0.4.0` | Gain |
|---|---:|---:|---:|
| **Complementary Reimagined r5.10.1 (Native 1440p)** | 62.2 FPS (`37.0` 1% low) | **116.2 FPS** (`80.7` 1% low) | **+86.8% FPS** |
| **Complementary Reimagined (Metal4FX Temporal 75%)** | 62.7 FPS (`37.6` 1% low) | **110.5 FPS** (`83.0` 1% low) | **+76.2% FPS** |
| **Complementary Reimagined (Metal4FX Spatial 75%)** | — | **119.8 FPS** (`96.2` 1% low) | **7.63 ms GPU** |
| **Complementary Reimagined (Temporal 75% + FG 2×)** | 60.2 eff FPS | **91.5 eff FPS** | **+52.2% eff FPS** |
| **Bliss v2.1.2 LPV (Metal4FX Temporal 75%)** | 60.0 FPS (`37.5` 1% low) | **93.3 FPS** (`67.8` 1% low) | **+55.5% FPS** |
| **Bliss v2.1.2 LPV (Metal4FX Spatial 75%)** | — | **118.8 FPS** (`90.2` 1% low) | **8.31 ms GPU** |
| **Solas Shader V3.10 VX (Metal4FX Temporal 75%)** | 61.0 FPS (`37.2` 1% low) | **99.1 FPS** (`69.3` 1% low) | **+62.5% FPS** |

## Verification

- `0` Clang warnings, `0` Metal API/GPU validation errors under `MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1`.
- All 22 automated unit & Metal GPU smoke tests pass on both Metal 4.0 and Metal 3.2.
