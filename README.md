<p align="center">
  <img src="release/modrinth/rhodium-core/icon.png" width="96" alt="Rhodium Core icon" />
  &nbsp;&nbsp;&nbsp;&nbsp;
  <img src="release/modrinth/iridis/icon.png" width="96" alt="Iridis icon" />
</p>

<h1 align="center">Rhodium Core &amp; Iridis</h1>

<p align="center">
  A native Apple Metal 4.0 rendering backend and Iris/OptiFine shaderpack loader for Minecraft Java 26.4 on Apple Silicon.
</p>

<p align="center">
  <a href="https://github.com/Nero2201/rhodium-core-iridis/releases"><img src="https://img.shields.io/github/v/release/Nero2201/rhodium-core-iridis?label=release" alt="Latest Release" /></a>
  <a href="https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/ci.yml"><img src="https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/ci.yml/badge.svg" alt="Build &amp; Verify" /></a>
  <a href="https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/release.yml"><img src="https://github.com/Nero2201/rhodium-core-iridis/actions/workflows/release.yml/badge.svg?event=push" alt="Release" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-blue.svg" alt="Apache-2.0 License" /></a>
</p>

<p align="center">
  <img src="release/modrinth/screenshots/01_complementary_metal4.png" alt="Complementary Reimagined running natively on Apple Metal 4.0" />
  <br />
  <sub>Complementary Reimagined r5.10.1 running natively on Apple Metal 4.0 (Apple M4 Pro, 2560×1440 Retina)</sub>
</p>

---

## About the Project

Minecraft Java 26.4 on macOS renders through Vulkan on top of MoltenVK. That works, but it leaves a lot of Apple Silicon performance and platform features on the table — and makes heavy shaderpacks rough to run at Retina resolutions.

This repository splits the work into **two separate Fabric mods**:

- **Rhodium Core** (`rhodium-core`) replaces Minecraft's graphics backend with a direct **Apple Metal 4.0 / Metal 3.2** implementation — including native **Hardware Ray Tracing (`MTLAccelerationStructure` BLAS/TLAS)** and **`MTL4FXTemporalDenoisedScaler`**. No OpenGL, no Vulkan, no MoltenVK. It talks straight to Metal via Java 25 FFM and a small Objective-C bridge (`librhodium_metal.dylib`). If you just play Vanilla Minecraft and want higher framerates, lower frame times, and smoother 120 Hz ProMotion pacing, you can install Rhodium Core completely on its own.
- **Iridis** (`iridis`) builds on top of Rhodium Core to load existing **Iris and OptiFine shaderpacks** — and now ships with **Iridis RT**, a built-in native **Metal 4.0 Hardware Ray Tracing** renderer (Minecraft RTX-style colored lighting, stained-glass sunlight, 1-bounce colored GI, and true 360° reflections) powered by Apple Silicon RT cores and the hardware MetalFX Ray-Tracing Denoiser.

## Screenshots

<table>
  <tr>
    <td width="50%">
      <img src="release/modrinth/screenshots/08_iridis_rt_colored_lights.png" alt="Iridis RT colored ray-traced lights and reflections" />
      <br /><sub><b>Iridis RT (Metal 4 Ray Tracing)</b> — colored emissive shadows, mirror reflections &amp; <code>MTL4FXTemporalDenoisedScaler</code></sub>
    </td>
    <td width="50%">
      <img src="release/modrinth/screenshots/09_iridis_rt_stained_glass_reflections.png" alt="Iridis RT stained-glass colored sunlight and metallic reflections" />
      <br /><sub><b>Iridis RT (Daytime)</b> — colored stained-glass sunlight shafts, Auto-PBR metals &amp; ray-traced water</sub>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="release/modrinth/screenshots/02_bliss_lpv_metal4.png" alt="Bliss v2.1.2 on Metal 4.0" />
      <br /><sub><b>Bliss v2.1.2 (LPV)</b> — volumetric clouds &amp; water reflections on Metal 4.0</sub>
    </td>
    <td width="50%">
      <img src="release/modrinth/screenshots/03_solas_vx_metal4.png" alt="Solas Shader V3.10 on Metal 4.0" />
      <br /><sub><b>Solas Shader V3.10 (VX)</b> — compute lighting &amp; custom storage images</sub>
    </td>
  </tr>
  <tr>
    <td width="50%">
      <img src="release/modrinth/screenshots/05_rhodium_core_settings_ui.png" alt="Rhodium Core Settings UI" />
      <br /><sub><b>Rhodium Core Settings</b> — Metal 4.0 / 3.2 switch, ProMotion pacing &amp; live GPU telemetry</sub>
    </td>
    <td width="50%">
      <img src="release/modrinth/screenshots/10_iridis_rt_menu.png" alt="Iridis Shaders &amp; MetalFX UI with Iridis RT" />
      <br /><sub><b>Iridis Shader Menu</b> — built-in Iridis RT, external Iris packs, MetalFX &amp; FrameGen 2×</sub>
    </td>
  </tr>
</table>

<details>
  <summary>F3 Debug Overlay Screenshots (Vanilla &amp; Complementary)</summary>
  <br />
  <p>
    <img src="release/modrinth/screenshots/04_rhodium_core_standalone_f3_metal4.png" alt="Rhodium Core standalone F3 overlay" />
  </p>
  <p>
    <img src="release/modrinth/screenshots/07_complementary_f3_metal4.png" alt="Complementary Reimagined F3 overlay" />
  </p>
</details>

## What's Inside

### Rhodium Core
- **Native Metal 4.0 (macOS 26+)** with automatic fallback to **Metal 3.2 (macOS 14–15)** — or manual switching in settings.
- Split-present `MTL4CommandQueue` submission with lazy `CAMetalDrawable` acquisition so world rendering doesn't stall waiting for scanout.
- Coalesced blit/mipmap passes, explicit `MTLResidencySet` tracking, and persistent `MTL4Archive` / `MTLBinaryArchive` disk caching (`rhodium-core-cache/`).
- Zero-copy Unified Memory (UMA) buffer uploads and quantized **ProMotion 120 Hz** frame pacing.
- **Native Metal 4.0 Hardware Ray Tracing (`MTLAccelerationStructure`):** BLAS/TLAS construction (`MTL4PrimitiveAccelerationStructureDescriptor` &amp; `MTL4InstanceAccelerationStructureDescriptor`), Metal 3.2 fallback, and hardware **`MTL4FXTemporalDenoisedScaler`** ray-tracing denoiser/upscaler.
- Built-in settings screen (**Options → Video Settings → Rhodium Core Settings…**) and live F3 GPU telemetry.

### Iridis
- **Built-in Iridis RT (Metal 4.0 Hardware Ray Tracing):** Minecraft RTX-style native path tracer with incremental per-chunk BLAS caching, 360° TLAS reflections (including behind-camera geometry), soft area sun/moon shadows with cutout leaf alpha-testing and **colored stained-glass sunlight transmission**, **colored ray-traced block lights** (torches, soul/sea lanterns, lava, redstone, froglights, held lights), 1-bounce colored GI, Auto-PBR metals/gems/rain puddles, Snell water refraction &amp; underwater caustics, AgX filmic tonemapping, and **Apple `MTL4FXTemporalDenoisedScaler`**.
- Runtime **GLSL → SPIR-V → MSL** compiler with multi-threaded PSO compilation and disk caching (`iridis-cache/`).
- Shadow maps, full MRT G-Buffers (`colortex0..15`), deferred/composite/final chains, compute shaders, SSBOs, 1D/2D/3D custom storage images, custom uniform expressions, and Overworld / Nether / End dimensions.
- **LabPBR / OldPBR** resource pack support (`_n.png` normal &amp; `_s.png` specular mipmapped atlases).
- **MetalFX Spatial** (~0.4 ms) and **MetalFX Temporal** (Halton jitter + motion vectors + reactive mask), plus **Auto Dynamic Resolution** targeting 60 / 90 / 120 / 144 FPS.
- **Hardware Frame Generation 2×** on macOS 26+ (`MTL4FXFrameInterpolator`) using native `uiTexture` separation so the crosshair, hotbar, chat, and F3 text stay sharp.
- Ships with **Iridis Enhanced** (a lightweight built-in pack), full English &amp; German UI, and standard hotkeys: `O` (shader menu), `K` (toggle shaders), `R` (reload pack).

## Tested Shaderpacks & Benchmarks

Tested on an **Apple M4 Pro** (macOS 27.0, **2560×1440 Retina**, render distance 12, VSync off, no debug layers):

| Setup | Avg FPS | 1% Low | GPU Time |
| --- | ---: | ---: | ---: |
| Vanilla 26.4 (Rhodium Core standalone) | ~500+ FPS *(unthrottled)* | — | ~2.6 ms |
| Complementary Reimagined r5.10.1 (`CL=128`, Native 1440p) | 116.2 FPS | 80.7 FPS | 8.57 ms |
| Complementary Reimagined (MetalFX Spatial 75%) | 119.8 FPS | 96.2 FPS | 7.63 ms |
| Complementary Reimagined (MetalFX Temporal 75%) | 110.5 FPS | 83.0 FPS | 9.14 ms |
| Complementary Reimagined (Temporal 75% + FrameGen 2×) | 91.5 eff FPS | — | 12.57 ms |
| Bliss v2.1.2 LPV (MetalFX Spatial 75%) | 118.8 FPS | 90.2 FPS | 8.31 ms |
| Bliss v2.1.2 LPV (MetalFX Temporal 75%) | 93.3 FPS | 67.8 FPS | 10.82 ms |
| Solas Shader V3.10 VX (MetalFX Temporal 75%) | 99.1 FPS | 69.3 FPS | 10.19 ms |
| **Iridis RT — Metal 4 Hardware Ray Tracing** (MFX Denoiser 67%) | 37.1 FPS | — | 23.11 ms |
| **Iridis RT — Metal 4 Hardware Ray Tracing** (MFX Denoiser 67% + FrameGen 2×) | 62.0 eff FPS | — | 27.55 ms |

*Complementary Reimagined, Bliss v2.1.2, and Solas V3.10 are tested across the Overworld, Nether, and End. Other Iris/OptiFine packs may work out of the box too — if a pack fails to compile or renders strangely, please open an [issue](https://github.com/Nero2201/rhodium-core-iridis/issues) with your log and pack name.*

## Installation

### Requirements
- **Mac:** Apple Silicon (M1 or newer)
- **macOS:** macOS 14.0+ for Metal 3.2, **macOS 26.0+** for Metal 4.0 and Hardware Frame Generation
- **Minecraft:** Java Edition **26.4** with **Fabric Loader 0.20.1+**
- **Java:** Native **ARM64 (`aarch64`) Java 25+** *(make sure your launcher isn't running x86_64 Java under Rosetta)*

### Steps
1. Grab the latest JARs from the [Releases](https://github.com/Nero2201/rhodium-core-iridis/releases) page:
   - **Vanilla Metal only:** `rhodium-core-<version>+mc26.4.jar`
   - **With Shaderpacks:** both `rhodium-core-<version>+mc26.4.jar` and `iridis-<version>+mc26.4.jar`
2. Drop the JAR(s) into your Fabric `mods/` folder.
3. Put Iris/OptiFine `.zip` shaderpacks into `shaderpacks/` and press **`O`** in-game.

> **Mod compatibility:** Rhodium Core replaces the entire rendering backend, so **Sodium** and **Iris** aren't compatible (and aren't needed — Iridis bundles a clean-room `iridis-iris-api` layer for mods querying Iris's public v0 API). Intel Macs, Windows, and Linux are not supported.

## Repository Layout

```text
rhodium-core/      Standalone Metal 4.0 / 3.2 backend (Java 25 FFM + Objective-C bridge)
iridis/            Iris/OptiFine shaderpack compiler, render pipeline, MetalFX & UI
iridis-iris-api/   Clean-room Iris v0 API module (embedded in iridis)
release/modrinth/  Modrinth icons, descriptions, changelogs, and screenshots
docs/              Initial architecture notes and roadmap
```

## Building from Source

You'll need an Apple Silicon Mac with Xcode Command Line Tools (`clang`) and ARM64 JDK 25 installed:

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home

# Full build + unit & Metal GPU tests (with Apple Metal API/shader validation)
MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1 ./gradlew build -Porg.gradle.java.installations.paths="$JAVA_HOME"
```

Useful Gradle tasks:
- `./gradlew :rhodium-core:runClient` — launch Minecraft with Rhodium Core standalone
- `./gradlew :iridis:runClient` — launch Minecraft with Rhodium Core + Iridis
- Built JARs end up in `rhodium-core/build/libs/` and `iridis/build/libs/`.

Pushing a version tag (`git tag v0.5.0 && git push origin v0.5.0`) triggers `.github/workflows/release.yml` on a `macos-26` runner to build and publish both JARs, sources, and SHA-256 checksums automatically.

## License & Acknowledgments

Licensed under the **Apache License 2.0** — see [LICENSE](LICENSE), [NOTICE](NOTICE), and [LICENSES/](LICENSES/).

Built as a clean-room implementation inspired by the open-source Apple Silicon Minecraft rendering ecosystem (see [NOTICE](NOTICE) for full attributions).
