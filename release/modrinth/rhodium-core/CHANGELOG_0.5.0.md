# Rhodium Core `0.5.0+mc26.4` — Native Metal 4.0 Hardware Ray Tracing & MetalFX Denoiser

### New Features
- **Native Hardware Ray Tracing (`MTLAccelerationStructure` BLAS/TLAS):**
  - Added `rhodium_accel_build_blas`, `rhodium_accel_build_tlas`, `rhodium_compute_bind_accel`, `rhodium_compute_use_resource`, and `rhodium_buffer_gpu_address` across both **Metal 4.0** (`MTL4PrimitiveAccelerationStructureDescriptor`, `MTL4InstanceAccelerationStructureDescriptor`, `MTLIndirectAccelerationStructureInstanceDescriptor`, automatic `MTLResidencySet` tracking) and **Metal 3.2** (`MTLAccelerationStructureCommandEncoder`).
  - Exposes `MetalDevice.supportsRaytracing()`, `MetalBuffer.gpuAddress()`, and `MetalCommandEncoder.buildBlas / buildTlas / dispatchRayTracingCompute` for companion mods like **Iridis RT**.
- **Apple Silicon Hardware Ray-Tracing Denoiser (`MTL4FXTemporalDenoisedScaler`):**
  - Added native `rhodium_mfx_denoised_create` / `rhodium_mfx_denoised_encode` + `MetalCommandEncoder.encodeMetalFxDenoised(...)` supporting simultaneous ray-tracing denoising and upscaling from diffuse/specular albedo, world-space normal, roughness, depth, motion vector, specular hit distance, and reactive mask guide textures on macOS 26+.
- **Metal 4 Stage Synchronization:**
  - Added `MTLStageAccelerationStructure` synchronization in Metal 4 compute and blit barriers so GPU-unpacked geometry buffers are safely visible to hardware BVH builders with zero GPU race conditions.
- **macOS 26 SDK CI Compatibility:**
  - Guarded macOS 27-only `reactiveMaskTextureUsage` selectors for clean zero-error builds on both macOS 26 and macOS 27 SDKs.

### Compatibility
- Minecraft **26.4**, Fabric Loader `0.20.1+`, ARM64 **Java 25+**, Apple Silicon (`M1`–`M4`).
- Pairs with **Iridis `0.5.0+mc26.4`** for built-in **Iridis RT** hardware ray tracing and Iris/OptiFine shaderpacks.
