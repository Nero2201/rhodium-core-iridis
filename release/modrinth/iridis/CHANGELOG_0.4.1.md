# Iridis `0.4.1+mc26.4` — Updated for Rhodium Core Backend

Updates Iridis to build cleanly on **Rhodium Core `0.4.1+`** (`depends: rhodium-core >= 0.4.1`), aligning all backend API references, Video Settings headers, shaderpack menu labels, and localization strings (`en_us` / `de_de`) with the new **Rhodium Core** name.

## Changes

- Migrated dependency from legacy `iridium` to **`rhodium-core`** (`>=0.4.1`) and `dev.rhodium.*` backend APIs.
- Updated UI badges, tooltips, and localization strings (`Off — Vanilla Rhodium Core`, `Iridis Shaders (Rhodium Core Metal 4.0)`).
- Includes all `0.4.0` performance optimizations (per-target Apple Silicon DCC preservation, TBDR vertex/fragment overlap hints, pre-resolved sampler tables, single-call native batch binding, and zero-GC shadow batches).

## Verification

- Verified with `0` Metal API/GPU validation errors under `MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1` and 22/22 automated tests passing.
