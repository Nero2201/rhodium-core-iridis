# Iridis — Codebase-Analyse, Architekturvergleich & Entwicklungsplan

> [!IMPORTANT]
> **Ziel:** „Iridis“ — ein modularer, nativer **Apple-Metal-Renderer** für **Minecraft Java Edition 26.4 (Fabric, Java 25)** mit **Iris-/OptiFine-Shaderpack-Kompatibilität** (`GLSL → SPIR-V → MSL`), ohne OpenGL, Vulkan oder MoltenVK, optimiert für **Apple Silicon (insb. M4 Pro, 120 FPS)** und perspektivisch **MetalFX**, **dynamische Auflösung** und **Frame Generation**.

---

## 1. Technische Rahmenbedingungen in Minecraft Java 26.4

Die Codeanalyse der 26.3/26.4-Repositories zeigt eine entscheidende architektonische Neuerung von Mojang:
- Seit **Minecraft 26.3 / 26.4** abstrahiert Mojang das Rendering über **RenderPearl** (`com.mojang.renderpearl.*`) mit sauber austauschbaren Backends (`GpuBackend`, `GpuDeviceBackend`, `GpuSurfaceBackend`, `CommandEncoderBackend`, `RenderPassBackend`).
- **Minecraft 26.4** verwendet **Java 25**, **Fabric Loom 1.19.x**, **Fabric Loader 0.20.1**, **SDL3** (`org.lwjgl.sdl.SDLVideo` / `SDLMetal` mit `SDL_WINDOW_METAL` statt GLFW) sowie bereits mitgelieferte **LWJGL-Shaderc**- und **LWJGL-SPIRV-Cross**-Bindings (`org.lwjgl.util.shaderc`, `org.lwjgl.util.spvc`).
- Dadurch kann ein nativer Metal-Renderer **direkt als erstklassiges `GpuBackend`** neben Vulkan und OpenGL registriert werden (über `PreferredGraphicsApi#getBackendsToTry`), **vollständig ohne OpenGL, Vulkan oder MoltenVK**.

---

## 2. Detaillierter Vergleich der 9 Open-Source-Projekte

### 2.1 Übersichtsmatrix

| Projekt | Architektur & Native-Bridge | Rendering-Pipeline | Shader-Compiler & Shaderpacks | MC-Version | Lizenz | Eignung für Iridis |
|---|---|---|---|---|---|---|
| **`riccqi/ciderlight`** | RenderPearl `GpuBackend` + **Java 25 FFM** (`Linker.nativeLinker()`) + kompakte Obj-C-ARC-Bridge (`ciderlight.m`, ~2k LOC, 18 Mixins) | Nativ Metal 3, SDL3 `CAMetalLayer`, FramePacer, Apple-Tile-Memory / Framebuffer Fetch, Deferred Clears, Merged Subpasses | Vanilla GLSL→SPIR-V (RenderPearl) → MSL 3.0 via **LWJGL SPIRV-Cross**. Eigene `.metal`-Shader, **keine** Iris-/OptiFine-Packs | **26.4.1** (Fabric + NeoForge, Loom 1.19) | **Apache-2.0** | **Beste Referenz für den MC-26.4-Metal-Core** (schlank, FFM, 26.4-nativ, sauberste Architektur) |
| **`BattledGamerCF/Cadence`** | Fork aus `mcopt` + `minecraft-metal-renderer/shader-loader`; RenderPearl `GpuBackend`, Java FFM + große Obj-C/C-Lib (`libmcmetal.dylib`, 12,4k LOC) + Swift-Helper, **300 Mixins** | Metal 3 (+ Metal 4 `mcm4.m`), **MetalFX** (`mcfx.m`), **Frame Generation** (`mcfg.m`), HDR, eigener Terrain-Mesher (`mcown.m`), GPU-Culling, Audio/Net/CreateML-Extras | **Stärkste Apache/MIT-Iris-Shaderpack-Pipeline**: GLSL→SPIR-V (`Shaderc`) → MSL (`SPIRV-Cross`), **23/25 Packs** (BSL, Complementary, Bliss, Sildur's, MakeUp, Photon), >16-Sampler-Constexpr-Folding, Compute/SSBO, Multi-Tier-Cache, Clean-Room `irisapi/` | **26.3** (Loom 1.17, noch nicht auf 26.4/SDL3) | **Apache-2.0** (+ MIT `shaders/`) | **Beste Vorlage für Shaderpack-Features, MetalFX & FrameGen**, aber als Komplett-Fork zu monolithisch (91k Java LOC, 300 Mixins, starker Scope-Creep) |
| **`Kausik-Velaga/minecraft-metal-renderer`** | Sehr sauberes 3-Modul-Design: Core (`MetalBackend`, C++/Obj-C++ **JNI**) + `shader-loader/` + `scene-optimizer/` | RenderPearl `GpuBackend`, CMake+JNI (`libminecraft_metal.dylib`), strikte Trennung Renderer / Shader-Loader / Optimizer, GPU-Smoke- & Compat-Tests | **`shader-loader/`**: Eigenständiger **MIT**-OptiFine/Iris-Loader + `ShaderCompatibilityCompiler` (LWJGL Shaderc + SPIRV-Cross, **ohne** AGPL `glsl-transformer`!), Shadow-Pass, MRT, FrameUniforms | **26.3** (Loom 1.18.2) | **MIT** | **Beste modulare Architekturvorlage** & lizenzsaubere Grundlage für `iridis-shaderpack` (MIT) |
| **`noahdunnagan/mcopt`** | Pionier-RenderPearl-`GpuBackend`, Java FFM, non-ARC Obj-C (`mcmetal.m`, 6k LOC), eigener Terrain-Mesher (`own/`), LOD, 97 Mixins | Nativ Metal 3, >1200 FPS auf M4 ohne Sodium | Vanilla SPIR-V → MSL (SPIRV-Cross), **keine** Iris-/OptiFine-Shaderpacks | **26.3** (Loom 1.17) | **Apache-2.0** | Historische Basis von Cadence & `minecraft-metal-shaders`; für 26.4 ist `ciderlight` deutlich sauberer |
| **`ssquadteam/mcopt-fork`** | Älterer Fork von `mcopt` 0.2.0-alpha.3 mit harter Sodium-0.9.3-Kopplung + frühem `mcframegen.m` | Metal + Sodium-Terrain-Hooks | Nur Vanilla SPIR-V → MSL, **keine** Shaderpacks | **26.3** (pinnt Sodium 0.9.3-alpha.1) | **Apache-2.0 + PolyForm Shield 1.0.0** (kopierte Sodium-Dateien!) | **Ungeeignet** — veraltet, Sodium-gekoppelt und lizenzrechtlich mit PolyForm Shield belastet |
| **`GaelQuinta/minecraft-metal-shaders`** | Fork von `mcopt` mit riesiger nativer MSL-Shader-Suite (87k Java LOC, 35k Obj-C LOC, 40k `.metal` LOC, 146 Mixins) | Nativ Metal 3, starke Apple-Silicon-Optimierungen (Tile-Memory, TAAU, ProMotion 120 Hz Pacing, GI, volumetrische Wolken) | Handgeschriebene MSL-Shader; **keine** Iris-/OptiFine-Shaderpack-Unterstützung | **26.3** (Loom 1.17) | **Apache-2.0** (+ MIT-Teile aus Photon/SE/MJP) | Nützliche Referenz für 120-Hz-ProMotion-Pacing & Apple-Silicon-Taktiken, aber keine Shaderpack-Engine |
| **`webblepebbles/MetalRender`** | RenderPearl `GpuBackend`, JNI + C++/Obj-C++ (51k C++ LOC, 15k Obj-C++ LOC), **Metal 4 API** (`MTL4CommandQueue`, `MTL4ArgumentTable`) | Metal 4 (erfordert macOS 27+), Mesh-Shader, MetalFX, Nvidium-inspirierte Arena | Native C++ `spirv_translate.cpp` für Vanilla; **keine** Iris-/OptiFine-Shaderpacks | **26.4** (Fabric 0.20.1, Loom 1.19.7) | **GPL-3.0-only + Section 7 Additional Terms** | **Code nicht übernehmbar** — starkes Copyleft + restriktive Zusatzklauseln; nur als Referenz für MC-26.4- & Metal-4-APIs geeignet |
| **`IrisShaders/Iris`** | Shaderpack-Pipeline auf Sodium + RenderPearl (`GlRenderBackend`, `VulkanRenderBackend`, 208 Mixins) | OpenGL & Vulkan (auf macOS über **MoltenVK**, kein natives Metal!) | Vollständige OptiFine/Iris-Semantik via **`glsl-transformer` (AGPL-3.0)** + JCPP + Shaderc/SPIRV-Cross | **26.4** (`26.4`-Branch, benötigt Sodium 0.9.4) | **LGPL-3.0** + **AGPL-3.0 (`glsl-transformer`)** | **Nicht direkt verwendbar** (MoltenVK, Sodium-Pflicht, AGPL-Konflikt in `LICENSE-DEPENDENCIES`); dient als Referenzspezifikation für Iris-Uniforms, Pass-Semantik und `net.irisshaders.iris.api.v0` |
| **`CaffeineMC/Sodium`** | High-Performance Chunk-Mesher & Render-Optimierer (91 Mixins) | OpenGL / RenderPearl (`GlBackend`, `FrontendGpuDevice`), kein Metal-Backend | Nur Vanilla-/Sodium-Chunk-Shader | **26.4** (`dev`-Branch, 0.9.4) | **PolyForm Shield 1.0.0** (**Wettbewerbsverbot!**) | **Code rechtlich tabu** — die Noncompete-Klausel verbietet explizit jede Nutzung in konkurrierenden Renderern |

---

### 2.2 Lizenzrechtliche Bewertung & Kompatibilität

> [!WARNING]
> Drei der analysierten Projekte dürfen **keinesfalls** als Codebasis übernommen oder kopiert werden:
> 1. **`CaffeineMC/Sodium` (PolyForm Shield 1.0.0):** Explizite *Noncompete*-Klausel — verbietet die Nutzung zur Erstellung eines konkurrierenden Renderers.
> 2. **`IrisShaders/Iris` (`glsl-transformer` = AGPL-3.0):** Selbst Iris weist in `LICENSE-DEPENDENCIES` auf die Lizenz-Inkompatibilität hin. Zudem harte Kopplung an Sodium + OpenGL/Vulkan.
> 3. **`webblepebbles/MetalRender` (GPL-3.0-only + Section 7):** Starkes Copyleft mit zusätzlichen Einschränkungen (`ADDITIONAL-TERMS.md`), inkompatibel mit permissiven Apache-2.0-/MIT-Modulen.
> 4. **`ssquadteam/mcopt-fork`:** Enthält kopierte Sodium-Dateien unter PolyForm Shield 1.0.0.

**Lizenzentscheidung für Iridis:**
- **Apache License 2.0** für das Gesamtprojekt **Iridis**.
- Alle zulässigen Inspirations- und Komponentenquellen (`ciderlight` = Apache-2.0, `Cadence` = Apache-2.0, `mcopt` = Apache-2.0, `minecraft-metal-renderer` = MIT) sind **vollständig kompatibel mit Apache-2.0**.
- Jede direkt abgeleitete oder adaptierte Logik wird sauber in `NOTICE`, `LICENSES/` sowie Datei-Headern ausgewiesen (Apache-2.0 §4(b)/(d) & MIT-Notice).

---

## 3. Architekturentscheidung für „Iridis“

Anstatt ein einzelnes MC-26.3-Monolith-Projekt blind zu forken (wie Cadence mit 300 Mixins, Voice Control & CreateML) oder ein reines MC-26.4-Backend ohne Shaderpacks zu bauen (wie Ciderlight), wählt **Iridis** eine **saubere, modulare 3-Schicht-Architektur unter Apache-2.0**, die das Beste der analysierten Codebasen gezielt kombiniert:

```mermaid
flowchart TD
    MC["Minecraft 26.4 (Fabric, Java 25, SDL3, RenderPearl)"]
    API["iridis-iris-api (Apache-2.0 Clean-Room Iris v0 API)"]
    SP["iridis-shaderpack (Iris/OptiFine Pack-Loader, GLSL->SPIR-V->MSL Compiler, Multi-Pass Graph)"]
    MTL["iridis-metal (RenderPearl GpuBackend / GpuDeviceBackend, Java 25 FFM, FramePacer)"]
    NAT["libiridis_metal.dylib (Objective-C ARC: Metal 3+, MRT, Compute, MetalFX, ProMotion)"]
    GPU["Apple Silicon GPU (M4 Pro — UMA, TBDR, Tile Memory, 120 Hz)"]

    MC --> MTL
    MC --> SP
    SP --> MTL
    SP --> API
    MTL -->|"Java 25 FFM (Zero-JNI)"| NAT
    NAT --> GPU
```

### Warum diese Architektur optimal ist:
1. **Schlanker, 26.4-nativer Metal-Core (`iridis-metal`):**
   - Inspiriert von **`ciderlight`** (Java 25 FFM statt JNI-Boilerplate, Objective-C mit ARC, SDL3 `SDL_WINDOW_METAL`, sauberer `RenderPearl` `GpuBackend`/`GpuDeviceBackend`-Implementierung, Frame-Pacing & Deferred-Clear-Merging).
   - Von Anfang an ausgelegt für **Shaderpacks & 120 FPS auf M4 Pro**:
     - MRT bis 8 Color-Attachments (`colortex0..7`), Ping-Pong-Targets (`colortex0..15`), Depth/Shadow-Attachments (`depthtex0..2`, `shadowtex0..1`, `shadowcolor0..1`).
     - Erweiterte Argument-Bindung + **Constexpr-Sampler-Folding** (umgeht Apples Hardwarelimit von 16 Sampler-States pro Stage für komplexe Packs wie Complementary/Bliss/Pegasus).
     - **Compute-Pipelines** (`MTLComputePipelineState`), Storage-Buffer (SSBO), Storage-Texturen, Hardware-Mipmap-Blits und Feedback-Read-Kopien.
     - **MetalFX Spatial & Temporal Upscaling** (`iridis_metalfx.m`) sowie vorbereitete Schnittstellen für **dynamische Auflösung** und **Frame Generation**.
2. **Modulares Shaderpack- & Compiler-Subsystem (`iridis-shaderpack`):**
   - Inspiriert von der modularen Trennung in **`minecraft-metal-renderer/shader-loader` (MIT)** und den bewährten Kompatibilitätsregeln aus **`Cadence/shaders` (Apache-2.0/MIT)** — **100 % frei von AGPL `glsl-transformer`**.
   - **Vollständige `GLSL → SPIR-V → MSL`-Pipeline**:
     1. OptiFine/Iris-Pack-Loader (`.zip` & Ordner, `#include`, Dimensionen, `shaders.properties`, `block/entity/item.properties`, Optionen & Profile).
     2. `GlslCompatibilityTransformer`: Senkt Legacy-GLSL (120–450, `gl_FragData`, `DRAWBUFFERS`/`RENDERTARGETS`, `attribute`/`varying`, `gl_Vertex`/`gl_ModelViewMatrix`, Iris Core-Profile `vaPosition`/`modelViewMatrix`, Metal-Keyword-Escaping, UBO-Layout-Synthese `std140`) deterministisch auf RenderPearl/Vulkan-GLSL 450 ab.
     3. **LWJGL Shaderc** (`GLSL 450 → SPIR-V`).
     4. **LWJGL SPIRV-Cross** (`SPIR-V → MSL 3.1`) mit `FORCE_ZERO_INITIALIZED_VARIABLES`, Vertex-Y-Flip, Relaxed-Math-Policy und Resource-Remapping.
     5. **3-stufiger Cache** (In-Memory-LRU + Disk-Cache für translated GLSL, SPIR-V und MSL) mit Compiler-Fingerprint.
     6. **Multi-Pass-Runtime** (`shadow` → `gbuffers_*` → `deferred*` → `composite*` → `final`) inkl. vollständigem Iris-Uniform-Set (`FrameUniforms`) und fehlertolerantem Fallback.
3. **Clean-Room Iris API (`iridis-iris-api`):**
   - Bietet die öffentlichen Schnittstellen von `net.irisshaders.iris.api.v0` (Apache-2.0, ohne Iris-Quellcode), damit Drittanbieter-Mods erkennen, dass ein Shaderpack aktiv ist.

---

## 4. Mehrstufiger Entwicklungsplan

### Phase 1 — Fundament & lauffähiger nativer Metal-Prototyp (Priorität 1 — wird jetzt umgesetzt)
- [x] Code- und Lizenzanalyse aller 9 Referenzprojekte.
- [ ] **Gradle 9 + Fabric Loom 1.19.7 + Minecraft 26.4 + Java 25** Multi-Modul-Projekt (`iridis-metal`, `iridis-shaderpack`, `iridis-iris-api`) + `LICENSE`, `NOTICE`, `THIRD_PARTY_NOTICES.md`.
- [ ] **Native Objective-C Metal-Bridge (`libiridis_metal.dylib`)**:
  - `MTLDevice` (Apple Silicon Check, UMA, GPU-Family-Erkennung inkl. Apple9 / M4 Pro), `MTLCommandQueue`, `CAMetalLayer` (SDL3-Integration, ProMotion 120 Hz Refresh-Abfrage & Drawable-Prefetch).
  - Buffer (Shared UMA / Private GPU-only), Texturen (2D/3D/Cube/Array, MRT-Formate inkl. `RGBA16F`, `R11G11B10F`, `RGBA32F`, `Depth32Float`), TextureViews, Sampler, DepthStencilStates.
  - Render-Pipelines (Vertex-Descriptor, MRT bis 8 Targets, Blending, Culling, Conservative Depth, Relaxed Math) + Compute-Pipelines.
  - Command-Buffer-Lebenszyklus (`MTLCommandBuffer`, Blits, Mipmap-Generierung, Deferred-Clear-Merging, Draw / Indexed / MultiDraw / Indirect, GPU-Completion-Tracking, `MTLFXSpatialScaler` + `MTLFXTemporalScaler`).
- [ ] **Java 25 FFM-Backend (`iridis-metal`)**:
  - Vollständige Implementierung von Minecraft 26.4's `GpuBackend`, `GpuDeviceBackend`, `GpuSurfaceBackend`, `CommandEncoderBackend`, `RenderPassBackend`, `BackendRenderPipeline`, `GpuBuffer`, `GpuTexture`, `GpuTextureView`, `GpuSampler`, `GpuQueryPool`, `TransientMemory`.
  - `PreferredGraphicsApiMixin` (wählt Metal standardmäßig auf Apple Silicon, deaktivierbar via `-Diridis.disable=true` mit sauberem Fallback).
  - `MetalShaderCompiler` (`SpvModule` → `SPIRV-Cross` → MSL 3.1 + Disk/Memory-Cache + Reflection + Constexpr-Sampler-Support).
  - `FramePacer` (120 Hz ProMotion-Timing) & `RenderScaleController` (MetalFX + dynamische Auflösungs-Basis).

### Phase 2 — Iris-/OptiFine-Shaderpack-Compiler & Multi-Pass-Pipeline (wird jetzt als funktionsfähiger Prototyp umgesetzt)
- [ ] **`iridis-shaderpack` Pack-Parser**: `.zip` & Verzeichnisse, `#include`-Auflösung, `shaders.properties`, Optionen/Profile, Dimensionen (`world0`/`world-1`/`world1`), `block.properties` / `entity.properties` / `item.properties`.
- [ ] **`GlslCompatibilityTransformer` & `ShaderPackCompiler`**:
  - Vollständige `GLSL → SPIR-V (Shaderc) → MSL (SPIRV-Cross) → MTLLibrary`-Kette mit paralleler Kompilierung und Cache.
  - Unterstützung für Legacy-GLSL (120/130/150/330) und Core-Profile-GLSL (450), `DRAWBUFFERS`/`RENDERTARGETS`, `gl_FragData`, UBO-Uniform-Packing (`std140`), `shadow2D`/`texture2D`, Metal-Keyword-Escaping, Zero-Init.
- [ ] **Multi-Pass-Runtime & Uniform-Engine**:
  - `FrameUniforms` (alle Standard-OptiFine/Iris-Uniforms: Matrizen inkl. Previous-Frame, Sonne/Mond/Schatten, Zeit, Wetter, Kamera, Spielerstatus, Dimension, Nebel).
  - `PackRenderTargets` (MRT `colortex0..15` mit Ping-Pong, Format-/Clear-/Mipmap-Direktiven, `depthtex0..2`, `shadowtex0..1`, `shadowcolor0..1`).
  - `ShaderPackPipeline` & `ShadowPassRunner` (Shadow-Pass, G-Buffer-Routing über RenderPearl-Mixins, Deferred-, Composite- und Final-Pass, Feedback-Read-Copy, Compute-Dispatch).
  - `iridis-iris-api` (`net.irisshaders.iris.api.v0` Clean-Room-Implementierung).
  - Automatisierte Tests: Native-Metal-GPU-Smoke-Test (echtes Offscreen-Rendering + Pixel-Readback + MetalFX-Verifikation) und Shaderpack-End-to-End-Compiler-Test (echte OptiFine/Iris-GLSL-Programme → SPIR-V → MSL → `MTLDevice newLibraryWithSource:` auf lokaler Apple-Silicon-GPU!).

### Phase 3 — High-Throughput-Optimierungen für 120 FPS auf M4 Pro
- [ ] Indirect Draw / Chunk-Section-Batching & GPU-Frustum/Occlusion-Culling (`MTLIndirectCommandBuffer`).
- [ ] Apple-Silicon-TBDR-Optimierungen: Subpass-Merging über Tile-Memory (`[[color(n)]]`), `MTLLoadActionDontCare` / `MTLStoreActionDontCare` für transiente G-Buffer, Shadow-Reuse (jeden 2. Frame für stabile 120 FPS).
- [ ] In-Game Shaderpack-Auswahl- & Options-Screen (Iris-kompatible `<pack>.txt`-Konfiguration, Live-Reload ohne Neustart, `debugbuffer`-Diagnose).
- [ ] Umfassender Kompatibilitäts-Testlauf (Pack-Census-CLI) gegen BSL, Complementary Unbound/Reimagined, MakeUp UltraFast, Sildur's Vibrant, Bliss & Photon.

### Phase 4 — MetalFX, Dynamische Auflösung, Metal 4 & Frame Generation
- [ ] **Dynamische Auflösung (Auto-Scale)** mit geschlossenem GPU-Frametime-Regelkreis (Ziel: 8,33 ms / 120 FPS auf M4 Pro) + History-Buffer-Erhalt für TAA-Packs.
- [ ] **MetalFX Temporal Upscaler** (mit Motion-Vectors + Depth-Jitter) zusätzlich zum bereits integrierten Spatial Scaler.
- [ ] **Frame Generation** (Optical-Flow / Motion-Vector-Interpolation mit scharfem HUD & First-Person-Hand-Compositing).
- [ ] Optionaler **Metal 4 Fast-Path** (`MTL4CommandQueue` / `MTL4ArgumentTable` auf macOS 27+ / Apple Silicon M4+).
