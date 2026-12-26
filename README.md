# Rhodium Core & Iridis — Native Apple Metal 4.0 Renderer + Iris Shaderpack Loader for Minecraft 26.4

[![Build & Verify](https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/ci.yml/badge.svg)](https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/ci.yml)
[![Release](https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/release.yml/badge.svg)](https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/release.yml)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

Two cleanly separated, Apache-2.0 clean-room Fabric mods for **Minecraft Java Edition 26.4** on **Apple Silicon** (no OpenGL, Vulkan, or MoltenVK):

## Modules & Mods

| Mod / Module | Artifact | Description |
|---|---|---|
| **Rhodium Core** (`:rhodium-core`) | `rhodium-core-0.4.1+mc26.4.jar` | Standalone native **Apple Metal 4.0 & Metal 3.2** backend (`dev.rhodium.*`, `librhodium_metal.dylib`). Features Split-Present `MTL4CommandQueue`, lazy `CAMetalDrawable` acquisition, 6-slot reusable `MTL4CommandAllocator`/`MTL4CommandBuffer` ring, coalesced blit encoder, fine-grained TBDR stage barriers, zero-alloc batched FFM, `MTL4Compiler` + persistent `MTL4Archive`, `MTLResidencySet`, ProMotion 120 Hz pacing, Metal4FX / MetalFX primitives, standalone dropdown Settings UI, and F3 GPU telemetry. Can be used **completely without** any shader loader for maximum Vanilla Metal FPS. |
| **Iridis** (`:iridis`) | `iridis-0.4.1+mc26.4.jar` | Iris/OptiFine-compatible shaderpack loader built strictly on top of **Rhodium Core** (`depends: rhodium-core`). Provides GLSL → SPIR-V → MSL 4.0 compilation, per-target Apple Silicon DCC preservation, pre-resolved batched sampler binding, Shadow/G-Buffer/Compute/SSBO/Custom-Image pipelines, Overworld/Nether/End support, LabPBR/OldPBR atlases, Metal4FX Temporal (Halton jitter), Spatial, & HUD-safe FrameGen 2×, modern dropdown UI (`en_us` & `de_de`), hotkeys (`O`, `K`, `R`), and embedded Iris API (`:iridis-iris-api`). |

## Building & Testing (macOS Apple Silicon, JDK 25)

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1 ./gradlew build -Porg.gradle.java.installations.paths="$JAVA_HOME"
```

- Run standalone **Rhodium Core** (Vanilla Metal 4.0): `./gradlew :rhodium-core:runClient`
- Run **Rhodium Core + Iridis** (Metal 4.0 + Shaderpacks): `./gradlew :iridis:runClient`
- Modrinth release kit (English descriptions, changelogs, 512×512 icons, 2560×1440 screenshots): `release/modrinth/`
- Outputs:
  - `rhodium-core/build/libs/rhodium-core-0.4.1+mc26.4.jar`
  - `iridis/build/libs/iridis-0.4.1+mc26.4.jar`

## Automated CI & GitHub Releases

- **CI (`.github/workflows/ci.yml`):** Automatically builds the native Apple Silicon Metal 4.0/3.2 bridge (`librhodium_metal.dylib`), compiles all modules on `macos-26` (ARM64 + JDK 25), runs tests, verifies JAR packaging, and uploads build artifacts on every push & PR.
- **Auto-Release (`.github/workflows/release.yml`):** Push a version tag (e.g. `git tag v0.4.1 && git push origin v0.4.1`) or trigger **Actions → Release → Run workflow** to automatically build both JARs + sources + `SHA256SUMS.txt` on Apple Silicon (`macos-26`) and publish a GitHub Release with release notes pulled from `release/modrinth/`.

## License

Apache License 2.0. See [LICENSE](LICENSE), [NOTICE](NOTICE), and [LICENSES/](LICENSES/).
