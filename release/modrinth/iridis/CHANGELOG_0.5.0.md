# Iridis `0.5.0+mc26.4` — Iridis RT: Native Metal 4.0 Hardware Ray Tracing

### Highlights
- **Built-In `Iridis RT (Metal 4 Ray Tracing)` Mode:**
  - Select **Iridis RT** directly from the top of the shader menu (`O`) — no external shaderpack or resource pack required!
  - Compiles natively to Apple Metal in ~5 ms (from persistent Metal 4 binary archive) with zero GLSL/SPIR-V overhead.
- **Minecraft RTX-Style Lighting & Reflections on Apple Silicon RT Cores:**
  - **Incremental Hardware BLAS/TLAS Scene Manager:** Unpacks MC 26.4 chunk meshes directly on the GPU, caches per-section hardware BLASes across frames, and builds a 360° camera-relative TLAS (including behind-camera geometry for true off-screen reflections & shadows).
  - **Colored Ray-Traced Block Lights & Soft Shadows:** Multi-light RIS sampling over torches, lanterns, soul lanterns, sea lanterns, glowstone, lava, redstone, froglights, amethyst, beacons, copper bulbs, portals, and dynamic held light — casting crisp hardware ray-traced colored shadows with zero light bleeding through walls.
  - **Colored Stained-Glass Sunlight Transmission:** Sun rays passing through colored stained glass tint RGB light shafts onto floors, walls, and water.
  - **1-Bounce Colored Global Illumination:** Real hardware ray-traced diffuse color bounce and natural cave occlusion.
  - **Auto-PBR & LabPBR Materials + 360° Mirror/GGX Reflections:** Automatic physically-based materials for vanilla metals (gold, iron, copper, netherite), gems (diamond, emerald, amethyst, obsidian, lapis), polished blocks, dynamic rain puddles, and optional LabPBR `_n`/`_s` resource pack support.
  - **Ray-Traced Water & Glass:** True 3D reflections, Snell's-law underwater refraction, Beer-Lambert turquoise depth absorption, and animated underwater caustics.
- **Hardware `MTL4FXTemporalDenoisedScaler` & Frame Generation 2×:**
  - Denoises and upscales 1-SPP path-traced radiance natively via Apple's hardware RT denoiser (with joint-bilateral fallback on macOS 14–15), plus full compatibility with **MetalFX Frame Generation 2×** (62+ eff FPS at 2560×1440 Retina on Apple M4 Pro) and **AgX filmic tone mapping**.
- **Live Shader Options & Profiles:**
  - Includes `Ultra RTX`, `Balanced`, and `Performance` profiles plus live sliders for GI, colored lights, reflection roughness cutoff, RT chunk radius, shadow softness, exposure, bloom, Auto-PBR, and water caustics (English & German).

### Requirements
- Requires **Rhodium Core `0.5.0+mc26.4`**.
- Apple Silicon (`M3`/`M4` recommended for hardware RT; works on all RT-capable Apple Silicon Macs on macOS 14+, with Metal 4.0 + `MTL4FXTemporalDenoisedScaler` + FrameGen 2× on macOS 26+).
