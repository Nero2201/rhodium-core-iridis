package dev.iridis.shaderpack.rt;

/**
 * Native Apple Silicon Metal 4.0 / Metal 3.2 Hardware Ray Tracing MSL shader suite for Iridis RT.
 *
 * <p>Compiles directly into native Metal PSOs/CSOs (zero GLSL/SPIR-V overhead) and supports:
 * <ul>
 *   <li>Single-pass TBDR Primary G-Buffer (terrain SOLID/CUTOUT/TRANSLUCENT + opaque entities) writing
 *       all Apple {@code MTL4FXTemporalDenoisedScaler} guide buffers directly in place</li>
 *   <li>Hardware {@code metal::raytracing::intersector} path-tracing compute kernel with:
 *       soft area sun/moon shadows, cutout leaf alpha-testing, colored stained-glass sunlight
 *       transmission, multi-light RIS colored emissive area lighting + held dynamic light,
 *       1-bounce colored ray-traced GI, true 360-degree mirror & GGX specular reflections,
 *       Snell's-law water refraction with Beer-Lambert depth absorption and animated caustics,
 *       and physical Rayleigh/Mie sky + layered clouds</li>
 *   <li>Fallback spatio-temporal joint-bilateral denoiser for macOS 14-15 (Metal 3.2)</li>
 *   <li>Shaded first-person hand & translucent overlay pass, separable HDR bloom, and AgX filmic tonemapping</li>
 * </ul>
 */
public final class IridisRtShaders {
    public static final int RT_UNIFORMS_BYTES = 720;

    private IridisRtShaders() {}

    static final String COMMON_MSL = """
        #include <metal_stdlib>
        using namespace metal;

        // Material IDs matching RtMaterialTable.java
        constant uint MAT_WATER         = 1u;
        constant uint MAT_ICE           = 2u;
        constant uint MAT_GLASS         = 3u;
        constant uint MAT_GLASS_STAINED = 4u;
        constant uint MAT_POLISHED      = 5u;
        constant uint MAT_FOLIAGE       = 6u;
        constant uint MAT_SNOW          = 7u;
        constant uint MAT_SLIME         = 8u;

        constant uint MAT_GOLD          = 100u;
        constant uint MAT_IRON          = 101u;
        constant uint MAT_COPPER        = 102u;
        constant uint MAT_DIAMOND       = 103u;
        constant uint MAT_EMERALD       = 104u;
        constant uint MAT_AMETHYST      = 105u;
        constant uint MAT_NETHERITE     = 106u;
        constant uint MAT_OBSIDIAN      = 107u;
        constant uint MAT_LAPIS         = 108u;

        constant uint MAT_EMIT_TORCH          = 200u;
        constant uint MAT_EMIT_LANTERN        = 201u;
        constant uint MAT_EMIT_SOUL           = 202u;
        constant uint MAT_EMIT_SEA_LANTERN    = 203u;
        constant uint MAT_EMIT_GLOWSTONE      = 204u;
        constant uint MAT_EMIT_LAVA           = 205u;
        constant uint MAT_EMIT_REDSTONE       = 206u;
        constant uint MAT_EMIT_REDSTONE_LAMP  = 207u;
        constant uint MAT_EMIT_FROGLIGHT_OCHRE= 208u;
        constant uint MAT_EMIT_FROGLIGHT_VERD = 209u;
        constant uint MAT_EMIT_FROGLIGHT_PEARL= 210u;
        constant uint MAT_EMIT_BEACON         = 211u;
        constant uint MAT_EMIT_PURPLE         = 212u;
        constant uint MAT_EMIT_COPPER_BULB    = 213u;
        constant uint MAT_EMIT_FIRE           = 214u;
        constant uint MAT_EMIT_PORTAL         = 215u;

        struct RtFrameUniforms {
            float4x4 viewMat;               // 0
            float4x4 invViewMat;            // 64
            float4x4 projMat;               // 128 (Metal [0,1] Z, jittered)
            float4x4 unjitteredProjMat;     // 192 (Metal [0,1] Z, unjittered)
            float4x4 viewProjMat;           // 256
            float4x4 invViewProjMat;        // 320
            float4x4 prevViewProjMat;       // 384
            float4 cameraPosFractAndTime;   // 448: xyz=camFract, w=timeSec
            int4   cameraBlockPosAndFrame;  // 464: xyz=camBlockPos, w=frameCounter
            float4 cameraDeltaAndReset;     // 480: xyz=currCam-prevCam, w=resetFlag
            float4 sunDirAndElev;           // 496: xyz=world sunDir, w=sunDir.y
            float4 moonDirAndPhase;         // 512: xyz=world moonDir, w=moonPhase01
            float4 skyColorAndRain;         // 528: xyz=linear skyColor, w=rainStrength
            float4 fogColorAndWetness;      // 544: xyz=linear fogColor, w=wetness
            float4 resolutionAndNearFar;    // 560: xy=workW,workH, z=near, w=far
            float4 rtOptions1;              // 576: x=giStrength, y=coloredLightsStr, z=maxReflRough, w=sunSoftness
            float4 rtOptions2;              // 592: x=exposure, y=bloomStrength, z=autoPbr, w=waterCaustics
            float4 envFlags;                // 608: x=dimId(0/1/2), y=isEyeInWater, z=nightVision, w=thunder
            uint4  sceneCounts;             // 624: x=instanceCount, y=emitterCount, z=hasNormalAtlas, w=hasSpecAtlas
            float4 heldLightInfo;           // 640: xyz=heldLightRGB*intensity, w=heldStrength
            float4x4 skyCurrToPrevClip;     // 656
        };

        // Exact 64 bytes (matches RtWorldSceneManager.UNPACK_CHUNK_MSL)
        struct RtQuadMeta {
            float2 uv0;
            float2 uv1;
            float2 uv2;
            float2 uv3;
            float3 faceNormal;
            uint colorPacked;
            uint blockId;
            uint emissionAndLayer;
            uint pad0;
        };

        // Exact 32 bytes (matches RtWorldSceneManager)
        struct RtInstanceMeta {
            ulong quadMetaAddr;
            float ox;
            float oy;
            float oz;
            uint layerFlag;
            uint pad0;
            uint pad1;
        };

        // Exact 32 bytes (matches RtWorldSceneManager)
        struct RtEmitter {
            float4 posAndRadius;
            float4 colorAndIntensity;
        };

        inline float3 srgbToLinear(float3 c) {
            return pow(max(c, float3(0.0f)), float3(2.2f));
        }

        inline float3 linearToSrgb(float3 c) {
            return pow(max(c, float3(0.0f)), float3(1.0f / 2.2f));
        }

        inline float luma(float3 c) {
            return dot(c, float3(0.2126f, 0.7152f, 0.0722f));
        }

        inline float3 unpackBiomeTint(uint packed) {
            // MC 26.4 packedData1.y stores ARGB bytes (yzw = RGB)
            return float3(
                float((packed >> 8u) & 0xFFu),
                float((packed >> 16u) & 0xFFu),
                float((packed >> 24u) & 0xFFu)
            ) * (1.0f / 255.0f);
        }

        inline float hash21(float2 p) {
            p = fract(p * float2(123.34f, 456.21f));
            p += dot(p, p + 45.32f);
            return fract(p.x * p.y);
        }

        inline float valueNoise2D(float2 p) {
            float2 i = floor(p);
            float2 f = fract(p);
            float2 u = f * f * (3.0f - 2.0f * f);
            float a = hash21(i);
            float b = hash21(i + float2(1.0f, 0.0f));
            float c = hash21(i + float2(0.0f, 1.0f));
            float d = hash21(i + float2(1.0f, 1.0f));
            return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
        }

        inline float fbm2D(float2 p) {
            float v = 0.0f;
            float amp = 0.5f;
            for (int i = 0; i < 3; i++) {
                v += amp * valueNoise2D(p);
                p = p * 2.03f + float2(17.1f, 31.7f);
                amp *= 0.5f;
            }
            return v;
        }

        inline float3 waterWaveNormal(float3 worldPos, float3 baseNormal, float timeSec) {
            float2 uv = (abs(baseNormal.y) > 0.5f) ? worldPos.xz : float2(worldPos.x + worldPos.z, worldPos.y);
            float t = timeSec * 1.15f;
            float w1 = sin(uv.x * 2.7f + uv.y * 1.9f + t * 1.6f) * 0.5f
                     + cos(uv.x * 4.3f - uv.y * 3.1f - t * 2.1f) * 0.35f;
            float w2 = sin(uv.x * 6.1f - uv.y * 5.4f + t * 2.7f) * 0.25f
                     + (valueNoise2D(uv * 3.4f + float2(t * 0.45f, -t * 0.35f)) - 0.5f) * 0.85f;
            float eps = 0.09f;
            float2 uvX = uv + float2(eps, 0.0f);
            float2 uvZ = uv + float2(0.0f, eps);
            float hx = (sin(uvX.x * 2.7f + uvX.y * 1.9f + t * 1.6f) * 0.5f
                      + cos(uvX.x * 4.3f - uvX.y * 3.1f - t * 2.1f) * 0.35f
                      + sin(uvX.x * 6.1f - uvX.y * 5.4f + t * 2.7f) * 0.25f
                      + (valueNoise2D(uvX * 3.4f + float2(t * 0.45f, -t * 0.35f)) - 0.5f) * 0.85f) - (w1 + w2);
            float hz = (sin(uvZ.x * 2.7f + uvZ.y * 1.9f + t * 1.6f) * 0.5f
                      + cos(uvZ.x * 4.3f - uvZ.y * 3.1f - t * 2.1f) * 0.35f
                      + sin(uvZ.x * 6.1f - uvZ.y * 5.4f + t * 2.7f) * 0.25f
                      + (valueNoise2D(uvZ * 3.4f + float2(t * 0.45f, -t * 0.35f)) - 0.5f) * 0.85f) - (w1 + w2);
            float slopeScale = 0.032f;
            if (abs(baseNormal.y) > 0.5f) {
                return normalize(float3(-hx * slopeScale / eps, baseNormal.y, -hz * slopeScale / eps));
            }
            return normalize(baseNormal + float3(-hx, 0.0f, -hz) * 0.025f);
        }

        inline float4 resolveEmitterRgbi(uint blockId, uint emissionLevel) {
            float eScale = (emissionLevel > 0u) ? clamp(float(emissionLevel) / 15.0f, 0.35f, 1.0f) : 0.85f;
            switch (blockId) {
                case MAT_EMIT_TORCH:           return float4(1.00f, 0.58f, 0.18f, 14.0f * eScale);
                case MAT_EMIT_LANTERN:         return float4(1.00f, 0.66f, 0.26f, 17.0f * eScale);
                case MAT_EMIT_SOUL:            return float4(0.16f, 0.88f, 1.00f, 15.0f * eScale);
                case MAT_EMIT_SEA_LANTERN:     return float4(0.42f, 0.96f, 0.92f, 18.0f * eScale);
                case MAT_EMIT_GLOWSTONE:       return float4(1.00f, 0.78f, 0.34f, 18.0f * eScale);
                case MAT_EMIT_LAVA:            return float4(1.00f, 0.28f, 0.04f, 20.0f * eScale);
                case MAT_EMIT_REDSTONE:        return float4(1.00f, 0.09f, 0.06f, 11.0f * eScale);
                case MAT_EMIT_REDSTONE_LAMP:   return float4(1.00f, 0.62f, 0.22f, 17.0f * eScale);
                case MAT_EMIT_FROGLIGHT_OCHRE: return float4(1.00f, 0.86f, 0.45f, 17.0f * eScale);
                case MAT_EMIT_FROGLIGHT_VERD:  return float4(0.32f, 1.00f, 0.46f, 17.0f * eScale);
                case MAT_EMIT_FROGLIGHT_PEARL: return float4(0.95f, 0.45f, 1.00f, 17.0f * eScale);
                case MAT_EMIT_BEACON:          return float4(0.75f, 0.96f, 1.00f, 22.0f * eScale);
                case MAT_EMIT_PURPLE:          return float4(0.74f, 0.24f, 1.00f, 13.0f * eScale);
                case MAT_EMIT_COPPER_BULB:     return float4(1.00f, 0.48f, 0.16f, 15.0f * eScale);
                case MAT_EMIT_FIRE:            return float4(1.00f, 0.44f, 0.08f, 16.0f * eScale);
                case MAT_EMIT_PORTAL:          return float4(0.68f, 0.14f, 1.00f, 16.0f * eScale);
                default:
                    if (emissionLevel >= 3u) {
                        return float4(1.00f, 0.76f, 0.42f, 11.0f * eScale);
                    }
                    return float4(0.0f);
            }
        }

        struct PbrProps {
            float3 diffuseAlbedo;
            float3 specF0;
            float metallic;
            float roughness;
            float emissiveStrength;
            float3 normal;
        };

        inline PbrProps evaluateMaterial(
            uint blockId,
            float3 baseColorLin,
            uint emissionLevel,
            float skyLight01,
            float3 worldAbsPos,
            float3 geoNormal,
            float autoPbr,
            float wetness,
            float timeSec,
            bool hasSpecTex,
            float4 labSpec
        ) {
            PbrProps m;
            m.normal = geoNormal;
            m.roughness = 0.84f;
            m.metallic = 0.0f;
            m.specF0 = float3(0.04f);
            m.emissiveStrength = 0.0f;

            // Default texture-driven micro-roughness variation when Auto-PBR is enabled
            if (autoPbr > 0.5f) {
                float texLuma = luma(baseColorLin);
                m.roughness = clamp(0.86f - texLuma * 0.16f, 0.55f, 0.94f);

                if (blockId == MAT_WATER) {
                    m.roughness = 0.025f;
                    m.specF0 = float3(0.025f);
                    m.normal = waterWaveNormal(worldAbsPos, geoNormal, timeSec);
                } else if (blockId == MAT_ICE) {
                    m.roughness = 0.09f;
                    m.specF0 = float3(0.035f);
                } else if (blockId == MAT_GLASS || blockId == MAT_GLASS_STAINED) {
                    m.roughness = 0.03f;
                    m.specF0 = float3(0.045f);
                } else if (blockId == MAT_POLISHED) {
                    m.roughness = 0.18f;
                    m.specF0 = float3(0.06f);
                } else if (blockId == MAT_FOLIAGE) {
                    m.roughness = 0.72f;
                    m.specF0 = float3(0.03f);
                } else if (blockId == MAT_SNOW) {
                    m.roughness = 0.52f;
                    m.specF0 = float3(0.04f);
                } else if (blockId == MAT_SLIME) {
                    m.roughness = 0.12f;
                    m.specF0 = float3(0.05f);
                } else if (blockId == MAT_GOLD) {
                    m.roughness = 0.14f;
                    m.metallic = 1.0f;
                    m.specF0 = mix(float3(1.00f, 0.78f, 0.32f), baseColorLin, 0.50f);
                } else if (blockId == MAT_IRON) {
                    m.roughness = 0.20f;
                    m.metallic = 0.92f;
                    m.specF0 = mix(float3(0.80f, 0.82f, 0.86f), baseColorLin, 0.45f);
                } else if (blockId == MAT_COPPER) {
                    m.roughness = 0.22f;
                    m.metallic = 0.90f;
                    m.specF0 = mix(float3(0.95f, 0.60f, 0.42f), baseColorLin, 0.50f);
                } else if (blockId == MAT_DIAMOND) {
                    m.roughness = 0.06f;
                    m.metallic = 0.18f;
                    m.specF0 = float3(0.20f, 0.34f, 0.36f);
                } else if (blockId == MAT_EMERALD) {
                    m.roughness = 0.08f;
                    m.metallic = 0.15f;
                    m.specF0 = float3(0.10f, 0.28f, 0.14f);
                } else if (blockId == MAT_AMETHYST) {
                    m.roughness = 0.10f;
                    m.metallic = 0.14f;
                    m.specF0 = float3(0.22f, 0.12f, 0.28f);
                } else if (blockId == MAT_NETHERITE) {
                    m.roughness = 0.24f;
                    m.metallic = 0.88f;
                    m.specF0 = float3(0.32f, 0.29f, 0.31f);
                } else if (blockId == MAT_OBSIDIAN) {
                    m.roughness = 0.13f;
                    m.metallic = 0.08f;
                    m.specF0 = float3(0.08f, 0.06f, 0.12f);
                } else if (blockId == MAT_LAPIS) {
                    m.roughness = 0.16f;
                    m.metallic = 0.12f;
                    m.specF0 = float3(0.06f, 0.12f, 0.26f);
                }

                // Dynamic rain puddles on upward-facing outdoor surfaces
                if (wetness > 0.04f && blockId != MAT_WATER && blockId != MAT_FOLIAGE
                    && geoNormal.y > 0.72f && skyLight01 > 0.72f) {
                    float puddleNoise = fbm2D(worldAbsPos.xz * 0.22f);
                    float puddle = smoothstep(0.56f - wetness * 0.28f, 0.68f - wetness * 0.20f, puddleNoise) * wetness;
                    m.roughness = mix(m.roughness, 0.05f, puddle);
                    m.specF0 = mix(m.specF0, max(m.specF0, float3(0.045f)), puddle);
                }
            }

            // Optional LabPBR 1.3 _s atlas override when user equips a PBR resource pack
            if (hasSpecTex) {
                float labRough = clamp(pow(1.0f - labSpec.r, 2.0f), 0.03f, 0.98f);
                m.roughness = mix(m.roughness, labRough, 0.85f);
                if (labSpec.g >= (229.5f / 255.0f)) {
                    m.metallic = 1.0f;
                    m.specF0 = baseColorLin;
                } else if (labSpec.g > 0.01f) {
                    m.specF0 = float3(max(0.02f, labSpec.g));
                }
                if (labSpec.a < 0.999f && labSpec.a > 0.005f) {
                    m.emissiveStrength = max(m.emissiveStrength, labSpec.a * 4.5f);
                }
            }

            // Emissive strength for self-illuminated blocks
            if (blockId >= 200u || emissionLevel >= 3u) {
                float4 em = resolveEmitterRgbi(blockId, emissionLevel);
                if (em.w > 0.0f) {
                    // Preserve texture detail on luminous blocks while pushing vivid HDR bloom glow
                    float texBoost = clamp(luma(baseColorLin) * 1.55f + 0.45f, 0.45f, 1.8f);
                    m.emissiveStrength = max(m.emissiveStrength, (em.w * 0.28f) * texBoost);
                }
            }

            m.diffuseAlbedo = baseColorLin * (1.0f - m.metallic);
            return m;
        }
        """;

    /**
     * Primary RT G-Buffer shader for MC 26.4 GPU-indirect terrain chunks (SOLID HSR, CUTOUT, TRANSLUCENT).
     * Writes all 7 MetalFX Denoised Scaler guide textures in ONE Apple Silicon TBDR pass.
     */
    public static final String TERRAIN_GBUF_MSL = COMMON_MSL + """

        struct TerrainIn {
            int3 chunkPos        [[attribute(0)]];
            float visibility     [[attribute(1)]];
            int2 startOffsets    [[attribute(2)]];
        };

        struct TerrainVarying {
            float4 pos           [[position]];
            float3 camRelPos;
            float3 worldAbsPos;
            float3 geoNormal;
            float2 uv;
            float3 biomeTint;
            float ao;
            float2 lightmap01;
            uint blockId         [[flat]];
            uint emission        [[flat]];
        };

        struct GbufOut {
            float4 diffuseAlbedo [[color(0)]];
            float4 specAlbedo    [[color(1)]];
            float4 worldNormal   [[color(2)]];
            float  roughness     [[color(3)]];
            float4 matInfo       [[color(4)]]; // r=emissiveStr, g=blockId, b=skyLight01, a=blockLight01
            float2 motion        [[color(5)]]; // Metal pixel delta (prev - curr)
            float  reactive      [[color(6)]];
        };

        inline float3 unpack_mc_pos(int packed) {
            return float3(float((packed & 0xFF) - 7),
                          float(((packed >> 8) & 0xFF) - 7),
                          float(((packed >> 16) & 0xFF) - 7)) / 15.0f;
        }

        vertex TerrainVarying rt_gbuf_terrain_vert(
            TerrainIn in [[stage_in]],
            uint vid [[vertex_id]],
            constant RtFrameUniforms &u [[buffer(0)]],
            device const uint4 *terrainData [[buffer(15)]]
        ) {
            uint faceID = vid >> 2u;
            uint cornerID = vid & 3u;
            uint startOffset = uint(in.startOffsets.x) + faceID * 2u;
            uint4 pd1 = terrainData[startOffset];
            uint4 pd2 = terrainData[startOffset + 1u];

            float3 basePos = unpack_mc_pos(int(pd1.x));
            uint qBase = uint(in.startOffsets.y) + pd2.y * 8u;

            float4 c0 = as_type<float4>(terrainData[qBase + 0u]);
            float4 c1 = as_type<float4>(terrainData[qBase + 2u]);
            float4 c2 = as_type<float4>(terrainData[qBase + 4u]);
            float4 cMine = (cornerID == 0u) ? c0 : ((cornerID == 1u) ? c1 : ((cornerID == 2u) ? c2 : as_type<float4>(terrainData[qBase + 6u])));
            float vMine = as_type<float>(terrainData[qBase + cornerID * 2u + 1u].x);

            float3 localPos = basePos + cMine.xyz;
            float3 chunkDelta = float3(in.chunkPos - u.cameraBlockPosAndFrame.xyz);
            float3 camRel = localPos + chunkDelta - u.cameraPosFractAndTime.xyz;

            float3 e1 = c1.xyz - c0.xyz;
            float3 e2 = c2.xyz - c0.xyz;
            float3 nrm = cross(e1, e2);
            float nLen = length(nrm);
            nrm = (nLen > 1e-6f) ? (nrm / nLen) : float3(0.0f, 1.0f, 0.0f);

            uint lightPair = ((cornerID >> 1u) == 1u) ? pd2.x : pd1.w;
            uint light16 = (lightPair >> (16u * (cornerID & 1u))) & 0xFFFFu;
            float blockL = clamp(float(light16 & 0xFFu), 0.0f, 240.0f) * (1.0f / 240.0f);
            float skyL   = clamp(float((light16 >> 8u) & 0xFFu), 0.0f, 240.0f) * (1.0f / 240.0f);

            uint brightByte = (pd1.z >> (8u * cornerID)) & 0xFFu;
            float ao = clamp(float(brightByte) * (1.0f / 255.0f), 0.25f, 1.0f);

            TerrainVarying o;
            o.pos = u.viewProjMat * float4(camRel, 1.0f);
            o.camRelPos = camRel;
            o.worldAbsPos = localPos + float3(in.chunkPos);
            o.geoNormal = nrm;
            o.uv = float2(cMine.w, vMine);
            o.biomeTint = unpackBiomeTint(pd1.y);
            o.ao = ao;
            o.lightmap01 = float2(blockL, skyL);
            o.blockId = pd2.z;
            o.emission = pd2.w & 0xFu;
            return o;
        }

        inline float2 computePixelMotion(float3 camRelPos, float2 fragPosXY, constant RtFrameUniforms &u) {
            if (u.cameraDeltaAndReset.w > 0.5f) return float2(0.0f);
            float4 currUnj = u.unjitteredProjMat * (u.viewMat * float4(camRelPos, 1.0f));
            float4 prevClip = u.prevViewProjMat * float4(camRelPos + u.cameraDeltaAndReset.xyz, 1.0f);
            if (currUnj.w <= 1e-5f || prevClip.w <= 1e-5f) return float2(0.0f);
            float2 currNdc = currUnj.xy / currUnj.w;
            float2 prevNdc = prevClip.xy / prevClip.w;
            float2 currUv = float2(currNdc.x * 0.5f + 0.5f, 0.5f - currNdc.y * 0.5f);
            float2 prevUv = float2(prevNdc.x * 0.5f + 0.5f, 0.5f - prevNdc.y * 0.5f);
            float2 mv = (prevUv - currUv) * u.resolutionAndNearFar.xy;
            if (any(isnan(mv)) || any(isinf(mv))) return float2(0.0f);
            return mv;
        }

        inline GbufOut shadeTerrainGbuf(
            TerrainVarying in,
            bool isTranslucent,
            constant RtFrameUniforms &u,
            texture2d<float> blocksAtlas,
            texture2d<float> normalAtlas,
            texture2d<float> specAtlas,
            sampler blockSmp
        ) {
            float4 tex = blocksAtlas.sample(blockSmp, in.uv);
            float3 srgbCol = tex.rgb * in.biomeTint;
            // Subtle Minecraft corner AO preservation (real RT GI provides the primary occlusion!)
            float3 baseLin = srgbToLinear(srgbCol) * mix(0.80f, 1.0f, in.ao);
            baseLin = max(baseLin, float3(0.008f));

            bool hasSpec = (u.sceneCounts.w != 0u);
            float4 labSpec = hasSpec ? specAtlas.sample(blockSmp, in.uv) : float4(0.0f);

            float3 nrm = normalize(in.geoNormal);
            if (isTranslucent && dot(nrm, -in.camRelPos) < 0.0f) {
                nrm = -nrm;
            }
            // Optional LabPBR normal map perturbation in tangent space
            if (u.sceneCounts.z != 0u && in.blockId != MAT_WATER) {
                float4 labN = normalAtlas.sample(blockSmp, in.uv);
                float2 nXY = labN.xy * 2.0f - 1.0f;
                float nZ = sqrt(max(0.0f, 1.0f - dot(nXY, nXY)));
                float3 up = (abs(nrm.y) < 0.9f) ? float3(0.0f, 1.0f, 0.0f) : float3(1.0f, 0.0f, 0.0f);
                float3 T = normalize(cross(up, nrm));
                float3 B = cross(nrm, T);
                nrm = normalize(T * nXY.x + B * nXY.y + nrm * nZ);
            }

            PbrProps pbr = evaluateMaterial(
                in.blockId, baseLin, in.emission, in.lightmap01.y,
                in.worldAbsPos, nrm, u.rtOptions2.z, u.fogColorAndWetness.w,
                u.cameraPosFractAndTime.w, hasSpec, labSpec
            );

            // For water / glass, keep linear diffuse albedo floored nicely so MetalFX demodulation is clean
            float3 diffOut = pbr.diffuseAlbedo;
            if (in.blockId == MAT_WATER) {
                diffOut = mix(float3(0.05f, 0.20f, 0.24f), baseLin, 0.35f);
            } else if (in.blockId == MAT_GLASS || in.blockId == MAT_GLASS_STAINED) {
                diffOut = max(baseLin, float3(0.06f));
            }

            GbufOut out;
            out.diffuseAlbedo = float4(diffOut, 1.0f);
            out.specAlbedo    = float4(pbr.specF0, pbr.metallic);
            out.worldNormal   = float4(pbr.normal, 1.0f);
            out.roughness     = pbr.roughness;
            out.matInfo       = float4(pbr.emissiveStrength, float(in.blockId), in.lightmap01.y, in.lightmap01.x);
            out.motion        = computePixelMotion(in.camRelPos, in.pos.xy, u);
            float react = 0.0f;
            if (in.blockId == MAT_WATER) react = 0.42f;
            else if (in.blockId == MAT_GLASS || in.blockId == MAT_GLASS_STAINED || in.blockId == MAT_ICE) react = 0.22f;
            else if (pbr.emissiveStrength > 0.5f) react = 0.12f;
            out.reactive = react;
            return out;
        }

        fragment GbufOut rt_gbuf_terrain_frag_solid(
            TerrainVarying in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            texture2d<float> blocksAtlas [[texture(0)]],
            texture2d<float> normalAtlas [[texture(1)]],
            texture2d<float> specAtlas [[texture(2)]],
            sampler blockSmp [[sampler(0)]]
        ) {
            return shadeTerrainGbuf(in, false, u, blocksAtlas, normalAtlas, specAtlas, blockSmp);
        }

        fragment GbufOut rt_gbuf_terrain_frag_cutout(
            TerrainVarying in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            texture2d<float> blocksAtlas [[texture(0)]],
            texture2d<float> normalAtlas [[texture(1)]],
            texture2d<float> specAtlas [[texture(2)]],
            sampler blockSmp [[sampler(0)]]
        ) {
            if (blocksAtlas.sample(blockSmp, in.uv).a < 0.35f) {
                discard_fragment();
            }
            return shadeTerrainGbuf(in, false, u, blocksAtlas, normalAtlas, specAtlas, blockSmp);
        }

        fragment GbufOut rt_gbuf_terrain_frag_translucent(
            TerrainVarying in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            texture2d<float> blocksAtlas [[texture(0)]],
            texture2d<float> normalAtlas [[texture(1)]],
            texture2d<float> specAtlas [[texture(2)]],
            sampler blockSmp [[sampler(0)]]
        ) {
            float alpha = blocksAtlas.sample(blockSmp, in.uv).a;
            if (in.blockId != MAT_WATER && alpha < 0.04f) {
                discard_fragment();
            }
            return shadeTerrainGbuf(in, true, u, blocksAtlas, normalAtlas, specAtlas, blockSmp);
        }
        """;

    /**
     * Primary RT G-Buffer shader for opaque entities, mobs, chests, beds, and signs captured via
     * {@code GeometryDrawCapture} (128-byte unified vertex layout).
     */
    public static final String ENTITY_GBUF_MSL = COMMON_MSL + """

        struct EntityDrawUniforms {
            float4x4 drawModelView;
            float4x4 drawTexMat;
            float4 entityColor;
            float4 flags; // x=isEmissive, y=reactiveMask, z=0, w=0
        };

        struct EntityIn {
            float4 pos      [[attribute(0)]];
            float4 color    [[attribute(1)]];
            float4 uv0      [[attribute(2)]];
            float4 uv1      [[attribute(3)]];
            float3 normal   [[attribute(4)]];
        };

        struct EntityVarying {
            float4 pos [[position]];
            float3 camRelPos;
            float3 worldNormal;
            float4 color;
            float2 uv;
            float2 lm01;
        };

        struct GbufOut {
            float4 diffuseAlbedo [[color(0)]];
            float4 specAlbedo    [[color(1)]];
            float4 worldNormal   [[color(2)]];
            float  roughness     [[color(3)]];
            float4 matInfo       [[color(4)]];
            float2 motion        [[color(5)]];
            float  reactive      [[color(6)]];
        };

        vertex EntityVarying rt_gbuf_entity_vert(
            EntityIn in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            constant EntityDrawUniforms &d [[buffer(1)]]
        ) {
            float4 viewPos = d.drawModelView * float4(in.pos.xyz, 1.0f);
            float4 worldRel = u.invViewMat * viewPos;
            float3 viewN = normalize((d.drawModelView * float4(in.normal, 0.0f)).xyz);
            float3 worldN = normalize((u.invViewMat * float4(viewN, 0.0f)).xyz);

            EntityVarying o;
            o.pos = u.projMat * viewPos;
            o.camRelPos = worldRel.xyz;
            o.worldNormal = any(isnan(worldN)) ? float3(0.0f, 1.0f, 0.0f) : worldN;
            o.color = in.color;
            o.uv = (d.drawTexMat * float4(in.uv0.xy, 0.0f, 1.0f)).xy;
            o.lm01 = clamp(in.uv1.xy * (1.0f / 240.0f), float2(0.0f), float2(1.0f));
            return o;
        }

        fragment GbufOut rt_gbuf_entity_frag(
            EntityVarying in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            constant EntityDrawUniforms &d [[buffer(1)]],
            texture2d<float> tex0 [[texture(0)]],
            sampler smp0 [[sampler(0)]]
        ) {
            float4 t = tex0.sample(smp0, in.uv) * in.color;
            if (t.a < 0.1f) discard_fragment();
            float3 srgb = mix(t.rgb, d.entityColor.rgb, clamp(d.entityColor.a, 0.0f, 1.0f));
            float3 lin = max(srgbToLinear(srgb), float3(0.01f));

            float2 mv = float2(0.0f);
            if (u.cameraDeltaAndReset.w < 0.5f) {
                float4 currUnj = u.unjitteredProjMat * (u.viewMat * float4(in.camRelPos, 1.0f));
                float4 prevClip = u.prevViewProjMat * float4(in.camRelPos + u.cameraDeltaAndReset.xyz, 1.0f);
                if (currUnj.w > 1e-5f && prevClip.w > 1e-5f) {
                    float2 cNdc = currUnj.xy / currUnj.w;
                    float2 pNdc = prevClip.xy / prevClip.w;
                    float2 cUv = float2(cNdc.x * 0.5f + 0.5f, 0.5f - cNdc.y * 0.5f);
                    float2 pUv = float2(pNdc.x * 0.5f + 0.5f, 0.5f - pNdc.y * 0.5f);
                    mv = (pUv - cUv) * u.resolutionAndNearFar.xy;
                    if (any(isnan(mv)) || any(isinf(mv))) mv = float2(0.0f);
                }
            }

            float3 n = normalize(in.worldNormal);
            if (dot(n, -in.camRelPos) < 0.0f) n = -n;

            GbufOut out;
            out.diffuseAlbedo = float4(lin, 1.0f);
            out.specAlbedo    = float4(0.04f, 0.04f, 0.04f, 0.0f);
            out.worldNormal   = float4(n, 1.0f);
            out.roughness     = 0.65f;
            out.matInfo       = float4(d.flags.x, 0.0f, in.lm01.y, in.lm01.x);
            out.motion        = mv;
            out.reactive      = max(0.65f, d.flags.y);
            return out;
        }
        """;

    /**
     * Core Apple Silicon Hardware Ray Tracing compute kernel ({@code #include <metal_raytracing>}).
     * Executes soft area sun/moon shadows with colored stained-glass transmission, multi-light RIS
     * colored emissive area lighting + held dynamic light, 1-bounce colored ray-traced GI, true 360-degree
     * mirror/GGX reflections, Snell's-law water refraction with underwater caustics, and physical sky + clouds.
     */
    public static final String RT_TRACE_COMPUTE_MSL = COMMON_MSL + """
        #include <metal_raytracing>
        using namespace metal::raytracing;

        constant uint MASK_SOLID       = 0x01u;
        constant uint MASK_CUTOUT      = 0x02u;
        constant uint MASK_TRANSLUCENT = 0x04u;
        constant uint MASK_ALL         = 0x07u;
        constant uint MASK_OPAQUE      = 0x03u;

        // Fast spatio-temporal PCG RNG seeded per pixel & frame
        struct Rng {
            uint state;
            inline float next() {
                state = state * 747796405u + 2891336453u;
                uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
                word = (word >> 22u) ^ word;
                return float(word) * (1.0f / 4294967296.0f);
            }
            inline float2 next2() {
                return float2(next(), next());
            }
        };

        inline Rng makeRng(uint2 px, uint frame) {
            uint h = px.x * 1973u + px.y * 9277u + (frame + 1u) * 26699u;
            h = (h ^ (h >> 16u)) * 0x45d9f3bu;
            h = (h ^ (h >> 16u)) * 0x45d9f3bu;
            Rng r;
            r.state = h ^ (h >> 16u) | 1u;
            return r;
        }

        inline void buildOrthonormalBasis(float3 n, thread float3 &t, thread float3 &b) {
            float s = (n.z >= 0.0f) ? 1.0f : -1.0f;
            float a = -1.0f / (s + n.z);
            float c = n.x * n.y * a;
            t = float3(1.0f + s * n.x * n.x * a, s * c, -s * n.x);
            b = float3(c, s + n.y * n.y * a, -n.y);
        }

        inline float3 sampleCosineHemisphere(float3 n, float2 xi) {
            float phi = 6.2831853f * xi.x;
            float r = sqrt(xi.y);
            float3 localDir = float3(r * cos(phi), r * sin(phi), sqrt(max(0.0f, 1.0f - xi.y)));
            float3 t, b;
            buildOrthonormalBasis(n, t, b);
            return normalize(t * localDir.x + b * localDir.y + n * localDir.z);
        }

        inline float3 sampleGgxHalfVector(float3 n, float roughness, float2 xi) {
            float a = max(0.02f, roughness * roughness);
            float a2 = a * a;
            float phi = 6.2831853f * xi.x;
            float cosTheta = sqrt(max(0.0f, (1.0f - xi.y) / max(1e-5f, 1.0f + (a2 - 1.0f) * xi.y)));
            float sinTheta = sqrt(max(0.0f, 1.0f - cosTheta * cosTheta));
            float3 localH = float3(sinTheta * cos(phi), sinTheta * sin(phi), cosTheta);
            float3 t, b;
            buildOrthonormalBasis(n, t, b);
            return normalize(t * localH.x + b * localH.y + n * localH.z);
        }

        inline float3 fresnelSchlick(float cosTheta, float3 F0) {
            float f = pow(clamp(1.0f - cosTheta, 0.0f, 1.0f), 5.0f);
            return F0 + (1.0f - F0) * f;
        }

        inline float3 evalGgxSpecular(float3 N, float3 V, float3 L, float roughness, float3 F0) {
            float NdotL = max(dot(N, L), 0.0f);
            float NdotV = max(dot(N, V), 1e-4f);
            if (NdotL <= 0.0f) return float3(0.0f);
            float3 H = normalize(V + L);
            float NdotH = max(dot(N, H), 0.0f);
            float VdotH = max(dot(V, H), 0.0f);
            float a = max(0.04f, roughness * roughness);
            float a2 = a * a;
            float denom = (NdotH * NdotH * (a2 - 1.0f) + 1.0f);
            float D = a2 / max(3.14159265f * denom * denom, 1e-5f);
            float k = (roughness + 1.0f);
            k = (k * k) * 0.125f;
            float G = (NdotV / (NdotV * (1.0f - k) + k)) * (NdotL / (NdotL * (1.0f - k) + k));
            float3 F = fresnelSchlick(VdotH, F0);
            return (D * G * F) / max(4.0f * NdotV * NdotL, 1e-4f);
        }

        inline float3 softClampRadiance(float3 c, float limit) {
            float l = luma(c);
            if (l <= limit) return c;
            return c * (limit / l);
        }

        // Physical Overworld / Nether / End sky + layered sunlit clouds + celestial discs + stars
        inline float3 evalSky(float3 dir, constant RtFrameUniforms &u, bool includeSunDisc) {
            float dimId = u.envFlags.x;
            float rain = u.skyColorAndRain.w;
            if (dimId > 1.5f) {
                // The End: deep cosmic indigo void + subtle violet horizon ring + crisp stars
                float elev = abs(dir.y);
                float3 col = mix(float3(0.06f, 0.03f, 0.11f), float3(0.012f, 0.008f, 0.024f), smoothstep(0.0f, 0.65f, elev));
                float band = exp(-pow((dir.y - 0.18f) * 5.0f, 2.0f));
                col += float3(0.09f, 0.03f, 0.15f) * band * (0.4f + 0.6f * fbm2D(dir.xz * 4.5f));
                return col;
            }
            if (dimId > 0.5f) {
                // The Nether: warm volcanic crimson atmospheric glow
                float elev = clamp(dir.y * 0.5f + 0.5f, 0.0f, 1.0f);
                return mix(float3(0.28f, 0.05f, 0.02f), float3(0.10f, 0.02f, 0.015f), elev);
            }

            float3 sunDir = normalize(u.sunDirAndElev.xyz);
            float3 moonDir = normalize(u.moonDirAndPhase.xyz);
            float sunElev = sunDir.y;

            float dayFactor    = smoothstep(-0.14f, 0.18f, sunElev);
            float sunsetFactor = exp(-pow((sunElev - 0.03f) / 0.16f, 2.0f));
            float nightFactor  = 1.0f - dayFactor;

            float yUp = max(dir.y, 0.0f);
            float horizon = pow(1.0f - yUp, 3.2f);

            // Day Rayleigh gradient
            float3 dayZenith  = float3(0.14f, 0.38f, 0.92f);
            float3 dayHorizon = float3(0.56f, 0.78f, 1.00f);
            float3 daySky = mix(dayZenith, dayHorizon, horizon);

            // Golden hour sunrise/sunset scatter
            float3 sunsetZenith  = float3(0.14f, 0.18f, 0.42f);
            float3 sunsetHorizon = float3(1.15f, 0.44f, 0.16f);
            float3 sunsetSky = mix(sunsetZenith, sunsetHorizon, pow(1.0f - yUp, 2.2f));

            // Night deep navy sky
            float3 nightZenith  = float3(0.008f, 0.014f, 0.036f);
            float3 nightHorizon = float3(0.022f, 0.036f, 0.072f);
            float3 nightSky = mix(nightZenith, nightHorizon, horizon);

            float3 sky = mix(nightSky, daySky, dayFactor);
            sky = mix(sky, sunsetSky, sunsetFactor * 0.78f);

            // Rain overcast desaturation
            float3 rainSky = mix(float3(0.03f, 0.04f, 0.055f), float3(0.26f, 0.30f, 0.36f), dayFactor);
            sky = mix(sky, rainSky, rain * 0.72f);

            // Mie forward scattering around sun
            float cosSun = max(dot(dir, sunDir), 0.0f);
            float mie = pow(cosSun, 10.0f) * 0.45f + pow(cosSun, 96.0f) * 1.4f;
            float3 sunTint = mix(float3(1.0f, 0.42f, 0.14f), float3(1.0f, 0.94f, 0.82f), smoothstep(-0.04f, 0.28f, sunElev));
            sky += sunTint * mie * (1.0f - rain * 0.85f) * smoothstep(-0.18f, 0.04f, sunElev);

            // Moon glow
            float cosMoon = max(dot(dir, moonDir), 0.0f);
            sky += float3(0.14f, 0.22f, 0.42f) * (pow(cosMoon, 16.0f) * 0.22f + pow(cosMoon, 128.0f) * 0.65f)
                 * nightFactor * (1.0f - rain * 0.85f);

            // Crisp pinpoint night stars
            if (includeSunDisc && nightFactor > 0.15f && dir.y > 0.03f) {
                float2 starCoord = (dir.xz / max(dir.y + 0.14f, 0.14f)) * 380.0f;
                float2 starGrid = floor(starCoord);
                float2 starLocal = fract(starCoord) - 0.5f;
                float st = hash21(starGrid);
                if (st > 0.992f) {
                    float dStar = length(starLocal);
                    float dotMask = smoothstep(0.32f, 0.08f, dStar);
                    float twinkle = 0.70f + 0.30f * sin(u.cameraPosFractAndTime.w * 2.5f + st * 400.0f);
                    float3 starTint = mix(float3(0.78f, 0.88f, 1.0f), float3(1.0f, 0.92f, 0.80f), fract(st * 113.0f));
                    sky += starTint * (dotMask * twinkle * 1.65f * nightFactor * (1.0f - rain) * smoothstep(0.03f, 0.20f, dir.y));
                }
            }

            // Crisp solar & lunar discs for primary sky and mirror reflections
            if (includeSunDisc && rain < 0.85f) {
                float sunDisc = smoothstep(0.9986f, 0.99935f, dot(dir, sunDir));
                sky += sunTint * (sunDisc * 16.0f * (1.0f - rain) * smoothstep(-0.06f, 0.05f, sunElev));
                float moonDisc = smoothstep(0.9988f, 0.99945f, dot(dir, moonDir));
                sky += float3(0.75f, 0.85f, 1.0f) * (moonDisc * 2.8f * nightFactor * (1.0f - rain));
            }

            // Volumetric-feel layered clouds above horizon
            if (dir.y > 0.025f) {
                float cloudAlt = 140.0f;
                float2 cloudUv = (dir.xz / max(dir.y, 0.05f)) * cloudAlt * 0.0045f
                               + float2(u.cameraPosFractAndTime.w * 0.014f, u.cameraPosFractAndTime.w * 0.005f);
                float n1 = fbm2D(cloudUv);
                float n2 = fbm2D(cloudUv * 2.3f + float2(3.7f, -2.1f));
                float cloudDensity = smoothstep(0.49f - rain * 0.14f, 0.78f - rain * 0.10f, n1 * 0.72f + n2 * 0.28f);
                float horizonFade = smoothstep(0.025f, 0.24f, dir.y);
                cloudDensity *= horizonFade * 0.85f;
                if (cloudDensity > 0.005f) {
                    float litSample = fbm2D(cloudUv + sunDir.xz * 0.16f);
                    float selfShadow = clamp(0.45f + (n1 - litSample) * 1.8f + pow(cosSun, 6.0f) * 0.45f, 0.20f, 1.35f);
                    float3 cloudLit = mix(float3(0.06f, 0.09f, 0.16f), sunTint * 1.35f, dayFactor);
                    cloudLit = mix(cloudLit, float3(1.25f, 0.56f, 0.30f), sunsetFactor * 0.72f);
                    cloudLit = mix(cloudLit, float3(0.32f, 0.35f, 0.40f) * max(0.25f, dayFactor), rain * 0.75f);
                    float3 cloudDark = mix(float3(0.018f, 0.025f, 0.05f), float3(0.30f, 0.38f, 0.52f), dayFactor);
                    float3 cloudCol = mix(cloudDark, cloudLit, clamp(selfShadow, 0.0f, 1.0f));
                    sky = mix(sky, cloudCol, cloudDensity);
                }
            }

            // Below horizon ground reflection bounce tint
            if (dir.y < 0.0f) {
                float3 groundFade = mix(float3(0.01f, 0.015f, 0.025f), float3(0.16f, 0.20f, 0.24f), dayFactor);
                sky = mix(sky, groundFade, smoothstep(0.0f, -0.35f, dir.y));
            }
            return max(sky, float3(0.0f));
        }

        // Exact triangle UV interpolation + quad metadata unpack for any TLAS intersection
        struct HitSurface {
            float3 worldRelPos;
            float3 normal;
            float3 albedoLin;
            float alpha;
            uint blockId;
            uint emission;
            uint layerFlag;
            float dist;
        };

        inline HitSurface decodeHitSurface(
            ray r,
            float hitDist,
            uint instId,
            uint primId,
            float2 bary,
            device const RtInstanceMeta *instances,
            texture2d<float> blocksAtlas,
            sampler atlasSmp
        ) {
            RtInstanceMeta inst = instances[instId];
            device const RtQuadMeta *quads = (device const RtQuadMeta *)inst.quadMetaAddr;
            uint quadIdx = primId >> 1u;
            bool secondTri = (primId & 1u) != 0u;
            RtQuadMeta q = quads[quadIdx];

            float w0 = 1.0f - bary.x - bary.y;
            float2 uv = secondTri
                ? (q.uv0 * w0 + q.uv2 * bary.x + q.uv3 * bary.y)
                : (q.uv0 * w0 + q.uv1 * bary.x + q.uv2 * bary.y);

            float4 tex = blocksAtlas.sample(atlasSmp, uv, level(0.0f));
            float3 tint = unpackBiomeTint(q.colorPacked);
            float3 n = q.faceNormal;
            if (dot(n, r.direction) > 0.0f) n = -n;

            HitSurface h;
            h.worldRelPos = r.origin + r.direction * hitDist;
            h.normal = n;
            h.albedoLin = max(srgbToLinear(tex.rgb * tint), float3(0.01f));
            h.alpha = tex.a;
            h.blockId = q.blockId;
            h.emission = q.emissionAndLayer & 0xFu;
            h.layerFlag = (q.emissionAndLayer >> 16u) & 0x3u;
            h.dist = hitDist;
            return h;
        }

        // Hardware ray-traced transmittance with cutout leaf alpha-testing AND stained-glass RGB tinting!
        inline float3 traceShadowTransmittance(
            float3 origin,
            float3 dir,
            float maxDist,
            instance_acceleration_structure tlas,
            device const RtInstanceMeta *instances,
            texture2d<float> blocksAtlas,
            sampler atlasSmp,
            bool allowTranslucentTint
        ) {
            intersector<triangle_data, instancing> inter;
            inter.assume_geometry_type(geometry_type::triangle);
            inter.force_opacity(forced_opacity::opaque);
            inter.accept_any_intersection(false);

            uint mask = allowTranslucentTint ? MASK_ALL : MASK_OPAQUE;
            float3 trans = float3(1.0f);
            float tMin = 0.015f;

            for (int hop = 0; hop < 3; hop++) {
                if (tMin >= maxDist - 0.01f) break;
                ray r;
                r.origin = origin;
                r.direction = dir;
                r.min_distance = tMin;
                r.max_distance = maxDist;

                auto res = inter.intersect(r, tlas, mask);
                if (res.type != intersection_type::triangle) {
                    return trans;
                }

                RtInstanceMeta inst = instances[res.user_instance_id];
                if (inst.layerFlag == 0u) {
                    return float3(0.0f); // Solid opaque occluder!
                }

                HitSurface hit = decodeHitSurface(
                    r, res.distance, res.user_instance_id, res.primitive_id,
                    res.triangle_barycentric_coord, instances, blocksAtlas, atlasSmp
                );

                if (inst.layerFlag == 1u) {
                    // Cutout (leaves, grass, iron bars, torches, flowers): exact pixel alpha test!
                    if (hit.alpha >= 0.35f) {
                        return float3(0.0f);
                    }
                    tMin = res.distance + 0.004f;
                    continue;
                }

                // Translucent layer: stained glass tints sunlight vividly RGB, water/clear glass transmit!
                if (hit.blockId == MAT_GLASS_STAINED) {
                    float3 glassTint = clamp(pow(hit.albedoLin, float3(0.65f)) * 1.65f, float3(0.04f), float3(1.15f));
                    trans *= mix(float3(1.0f), glassTint, 0.94f);
                } else if (hit.blockId == MAT_WATER) {
                    trans *= float3(0.84f, 0.94f, 0.98f);
                } else if (hit.blockId == MAT_ICE) {
                    trans *= float3(0.78f, 0.88f, 0.98f);
                } else {
                    trans *= (1.0f - hit.alpha * 0.25f);
                }
                if (max(trans.x, max(trans.y, trans.z)) < 0.03f) return float3(0.0f);
                tMin = res.distance + 0.012f;
            }
            return trans;
        }

        // Fast 1-hop sun shadow check for secondary GI/reflection bounce hits
        inline float traceSunVisibilityFast(
            float3 origin,
            float3 sunDir,
            float maxDist,
            instance_acceleration_structure tlas
        ) {
            intersector<triangle_data, instancing> inter;
            inter.assume_geometry_type(geometry_type::triangle);
            inter.force_opacity(forced_opacity::opaque);
            inter.accept_any_intersection(true);
            ray r;
            r.origin = origin;
            r.direction = sunDir;
            r.min_distance = 0.03f;
            r.max_distance = maxDist;
            auto res = inter.intersect(r, tlas, MASK_SOLID);
            return (res.type == intersection_type::triangle) ? 0.0f : 1.0f;
        }

        // Animated physical underwater caustics pattern
        inline float evalUnderwaterCaustics(float3 worldAbsPos, float3 sunDir, float timeSec) {
            float2 p = worldAbsPos.xz - sunDir.xz * (worldAbsPos.y / max(sunDir.y, 0.25f)) * 0.45f;
            float t = timeSec * 1.3f;
            float c1 = sin(p.x * 2.6f + sin(p.y * 2.1f + t)) * cos(p.y * 2.8f - sin(p.x * 2.3f - t * 0.8f));
            float c2 = sin(p.x * 4.1f - p.y * 3.4f - t * 1.4f) * cos(p.x * 3.2f + p.y * 4.5f + t * 1.1f);
            float v = abs(c1 + c2 * 0.65f);
            return pow(clamp(1.0f - v, 0.0f, 1.0f), 4.0f) * 2.2f;
        }

        // Shades a secondary hit (reflection, refraction, or GI bounce)
        inline float3 shadeSecondaryHit(
            HitSurface hit,
            float3 sunDir,
            float3 sunRad,
            float3 skyAmbient,
            instance_acceleration_structure tlas,
            device const RtEmitter *emitters,
            uint emitterCount,
            float coloredLightsStr,
            bool isDiffuseGiBounce,
            constant RtFrameUniforms &u
        ) {
            // Self-emissive surface hit (glowing blocks show vividly in reflections and bounce colored GI!)
            if (hit.blockId >= 200u || hit.emission >= 3u) {
                float4 em = resolveEmitterRgbi(hit.blockId, hit.emission);
                if (em.w > 0.0f) {
                    return em.rgb * (em.w * 0.34f) * mix(float3(1.0f), hit.albedoLin * 1.5f, 0.35f);
                }
            }

            float3 col = float3(0.0f);
            float ndl = max(dot(hit.normal, sunDir), 0.0f);
            if (ndl > 0.0f && luma(sunRad) > 0.001f) {
                float shadowDist = isDiffuseGiBounce ? 32.0f : 64.0f;
                float vis = traceSunVisibilityFast(hit.worldRelPos + hit.normal * 0.03f, sunDir, shadowDist, tlas);
                col += hit.albedoLin * sunRad * (ndl * vis);
            }
            // Hemisphere sky ambient on secondary hit
            float skyVis = (u.envFlags.x < 0.5f) ? (0.35f + 0.65f * max(hit.normal.y, 0.0f)) : 0.45f;
            col += hit.albedoLin * skyAmbient * skyVis;

            // Colored emitter lighting on glossy/water reflections (skipped on diffuse GI bounce for speed!)
            if (!isDiffuseGiBounce && emitterCount > 0u && coloredLightsStr > 0.01f) {
                uint step = max(1u, emitterCount / 6u);
                for (uint i = 0u; i < emitterCount; i += step) {
                    RtEmitter em = emitters[i];
                    float3 toL = em.posAndRadius.xyz - hit.worldRelPos;
                    float d2 = dot(toL, toL);
                    if (d2 > 196.0f) continue;
                    float d = sqrt(max(d2, 0.04f));
                    float ndlE = max(dot(hit.normal, toL / d), 0.0f);
                    if (ndlE > 0.0f) {
                        float atten = 1.0f / (d2 + 0.55f);
                        float fade = clamp(1.0f - d / 15.0f, 0.0f, 1.0f);
                        col += hit.albedoLin * em.colorAndIntensity.rgb * (em.colorAndIntensity.w * atten * fade * fade * ndlE * 0.36f * coloredLightsStr);
                    }
                }
            }
            return col;
        }

        // Fast 1-hop opaque bounce ray for diffuse GI (2.5x faster than multi-hop alpha-tested trace!)
        inline bool traceDiffuseGiRay(
            float3 origin,
            float3 dir,
            float maxDist,
            instance_acceleration_structure tlas,
            device const RtInstanceMeta *instances,
            texture2d<float> blocksAtlas,
            sampler atlasSmp,
            thread HitSurface &outHit
        ) {
            intersector<triangle_data, instancing> inter;
            inter.assume_geometry_type(geometry_type::triangle);
            inter.force_opacity(forced_opacity::opaque);
            inter.accept_any_intersection(false);
            ray r;
            r.origin = origin;
            r.direction = dir;
            r.min_distance = 0.02f;
            r.max_distance = maxDist;
            auto res = inter.intersect(r, tlas, MASK_SOLID);
            if (res.type != intersection_type::triangle) return false;
            outHit = decodeHitSurface(
                r, res.distance, res.user_instance_id, res.primitive_id,
                res.triangle_barycentric_coord, instances, blocksAtlas, atlasSmp
            );
            return true;
        }

        // Trace primary reflection / refraction ray skipping transparent alpha-tested cutout gaps
        inline bool traceSecondaryRay(
            float3 origin,
            float3 dir,
            float maxDist,
            uint mask,
            instance_acceleration_structure tlas,
            device const RtInstanceMeta *instances,
            texture2d<float> blocksAtlas,
            sampler atlasSmp,
            thread HitSurface &outHit
        ) {
            intersector<triangle_data, instancing> inter;
            inter.assume_geometry_type(geometry_type::triangle);
            inter.force_opacity(forced_opacity::opaque);
            inter.accept_any_intersection(false);

            float tMin = 0.018f;
            for (int hop = 0; hop < 2; hop++) {
                ray r;
                r.origin = origin;
                r.direction = dir;
                r.min_distance = tMin;
                r.max_distance = maxDist;
                auto res = inter.intersect(r, tlas, mask);
                if (res.type != intersection_type::triangle) {
                    return false;
                }
                HitSurface h = decodeHitSurface(
                    r, res.distance, res.user_instance_id, res.primitive_id,
                    res.triangle_barycentric_coord, instances, blocksAtlas, atlasSmp
                );
                if (h.layerFlag == 1u && h.alpha < 0.35f) {
                    tMin = res.distance + 0.005f;
                    continue;
                }
                outHit = h;
                return true;
            }
            return false;
        }

        kernel void iridis_rt_trace(
            constant RtFrameUniforms &u                    [[buffer(0)]],
            instance_acceleration_structure tlas           [[buffer(1)]],
            device const RtInstanceMeta *instances         [[buffer(2)]],
            device const RtEmitter *emitters               [[buffer(3)]],
            texture2d<float, access::read>  gAlbedo        [[texture(0)]],
            texture2d<float, access::read>  gSpec          [[texture(1)]],
            texture2d<float, access::read>  gNormal        [[texture(2)]],
            texture2d<float, access::read>  gRough         [[texture(3)]],
            texture2d<float, access::read>  gMatInfo       [[texture(4)]],
            texture2d<float, access::read>  gDepth         [[texture(5)]],
            texture2d<float, access::sample> blocksAtlas   [[texture(6)]],
            texture2d<float, access::write> outRadiance    [[texture(7)]],
            texture2d<float, access::write> outSpecHitDist [[texture(8)]],
            texture2d<float, access::write> gMotion        [[texture(9)]],
            sampler atlasSmp                               [[sampler(0)]],
            uint2 gid [[thread_position_in_grid]]
        ) {
            uint W = uint(u.resolutionAndNearFar.x);
            uint H = uint(u.resolutionAndNearFar.y);
            if (gid.x >= W || gid.y >= H) return;

            float2 uv = (float2(gid) + 0.5f) / u.resolutionAndNearFar.xy;
            float2 ndc = float2(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f);
            float depth = gDepth.read(gid).r;

            // Reconstruct primary world ray direction
            float4 farWorldH = u.invViewProjMat * float4(ndc.x, ndc.y, 1.0f, 1.0f);
            float3 rayDir = normalize(farWorldH.xyz / max(abs(farWorldH.w), 1e-5f));

            // ---- SKY PIXEL ----
            if (depth >= 0.99995f) {
                float3 skyCol = evalSky(rayDir, u, true);
                outRadiance.write(float4(skyCol, 1.0f), gid);
                outSpecHitDist.write(float4(256.0f, 0.0f, 0.0f, 0.0f), gid);
                // Write pure-rotation sky motion vector (gAlbedo=1, gReactive=0.25 already set via LOAD_CLEAR)
                float2 skyMv = float2(0.0f);
                if (u.cameraDeltaAndReset.w < 0.5f) {
                    float4 prevSky = u.skyCurrToPrevClip * float4(ndc.x, ndc.y, 1.0f, 1.0f);
                    if (prevSky.w > 1e-5f) {
                        float2 pNdc = prevSky.xy / prevSky.w;
                        float2 pUv = float2(pNdc.x * 0.5f + 0.5f, 0.5f - pNdc.y * 0.5f);
                        skyMv = (pUv - uv) * u.resolutionAndNearFar.xy;
                        if (any(isnan(skyMv)) || any(isinf(skyMv))) skyMv = float2(0.0f);
                    }
                }
                gMotion.write(float4(skyMv, 0.0f, 0.0f), gid);
                return;
            }

            // Reconstruct camera-relative world position from Metal [0,1] depth
            float4 worldH = u.invViewProjMat * float4(ndc.x, ndc.y, depth, 1.0f);
            float3 worldPos = worldH.xyz / max(abs(worldH.w), 1e-5f);
            float camDist = length(worldPos);
            float3 worldAbsPos = worldPos + float3(u.cameraBlockPosAndFrame.xyz) + u.cameraPosFractAndTime.xyz;
            float3 V = -worldPos / max(camDist, 1e-4f);

            float3 diffuseAlbedo = gAlbedo.read(gid).rgb;
            float4 specSample    = gSpec.read(gid);
            float3 specF0        = specSample.rgb;
            float  metallic      = specSample.a;
            float3 N             = normalize(gNormal.read(gid).xyz);
            if (any(isnan(N)) || length(N) < 0.1f) N = float3(0.0f, 1.0f, 0.0f);
            float  roughness     = clamp(gRough.read(gid).r, 0.02f, 0.99f);
            float4 matInfo       = gMatInfo.read(gid);
            float  emissiveStr   = matInfo.r;
            uint   blockId       = uint(matInfo.g + 0.5f);
            float  skyLight01    = matInfo.b;
            float  blockLight01  = matInfo.a;

            bool hasTlas = (u.sceneCounts.x > 0u);
            uint emitterCount = u.sceneCounts.y;
            float giStrength = u.rtOptions1.x;
            float coloredLightsStr = u.rtOptions1.y;
            float maxReflRough = u.rtOptions1.z;
            float sunSoftness = u.rtOptions1.w;
            bool waterCausticsOn = (u.rtOptions2.w > 0.5f);
            float dimId = u.envFlags.x;
            float rain = u.skyColorAndRain.w;

            Rng rng = makeRng(gid, uint(u.cameraBlockPosAndFrame.w));

            // Celestial light direction & physical radiance
            float3 sunDir  = normalize(u.sunDirAndElev.xyz);
            float3 moonDir = normalize(u.moonDirAndPhase.xyz);
            bool isDay = (sunDir.y > -0.04f);
            float3 lightDir = isDay ? sunDir : moonDir;
            float elev = lightDir.y;

            float3 directSunRad = float3(0.0f);
            float3 skyAmbient = float3(0.05f, 0.07f, 0.11f);
            if (dimId < 0.5f) {
                float rainAtten = 1.0f - rain * 0.72f;
                if (isDay) {
                    float elevFade = smoothstep(-0.04f, 0.14f, elev);
                    float3 sunCol = mix(float3(1.00f, 0.44f, 0.16f), float3(1.00f, 0.96f, 0.88f), smoothstep(0.0f, 0.32f, elev));
                    directSunRad = sunCol * (3.65f * elevFade * rainAtten);
                    skyAmbient = mix(float3(0.18f, 0.24f, 0.40f), float3(0.28f, 0.42f, 0.68f), smoothstep(0.0f, 0.35f, elev))
                               * mix(1.0f, 0.55f, rain);
                } else {
                    float moonFade = smoothstep(-0.04f, 0.18f, elev);
                    directSunRad = float3(0.18f, 0.28f, 0.52f) * (0.55f * moonFade * rainAtten);
                    skyAmbient = float3(0.025f, 0.042f, 0.085f);
                }
            } else if (dimId < 1.5f) {
                // Nether ambient crimson glow
                skyAmbient = float3(0.18f, 0.055f, 0.035f);
            } else {
                // End ambient violet light
                lightDir = normalize(float3(0.35f, 0.85f, 0.40f));
                directSunRad = float3(0.45f, 0.32f, 0.65f);
                skyAmbient = float3(0.09f, 0.06f, 0.16f);
            }

            float3 rayOrigin = worldPos + N * 0.022f;
            float specHitDist = 32.0f;

            // ---- 1. WATER / GLASS / ICE: FULL RAY-TRACED REFLECTION + SNELL REFRACTION + CAUSTICS ----
            if (hasTlas && (blockId == MAT_WATER || blockId == MAT_GLASS || blockId == MAT_GLASS_STAINED || blockId == MAT_ICE)) {
                float3 F = fresnelSchlick(max(dot(N, V), 0.0f), specF0);
                float3 reflDir = reflect(-V, N);
                if (dot(reflDir, N) < 0.02f) reflDir = normalize(reflDir + N * 0.08f);

                // Ray-traced 360-degree mirror reflection!
                HitSurface reflHit;
                float3 reflCol;
                if (traceSecondaryRay(rayOrigin, reflDir, 88.0f, MASK_OPAQUE, tlas, instances, blocksAtlas, atlasSmp, reflHit)) {
                    reflCol = shadeSecondaryHit(reflHit, lightDir, directSunRad, skyAmbient, tlas, emitters, emitterCount, coloredLightsStr, false, u);
                    specHitDist = reflHit.dist;
                } else {
                    reflCol = evalSky(reflDir, u, true);
                    specHitDist = 88.0f;
                }

                // Sun specular sparkle on water waves
                if (luma(directSunRad) > 0.001f && dot(N, lightDir) > 0.0f) {
                    float3 sunVis = traceShadowTransmittance(rayOrigin, lightDir, 88.0f, tlas, instances, blocksAtlas, atlasSmp, false);
                    reflCol += directSunRad * sunVis * evalGgxSpecular(N, V, lightDir, max(roughness, 0.045f), specF0) * 1.4f;
                }

                // Ray-traced Snell refraction / transmission through water, stained glass, or ice!
                float eta = (blockId == MAT_WATER) ? (1.0f / 1.333f) : ((blockId == MAT_ICE) ? (1.0f / 1.15f) : (1.0f / 1.03f));
                float3 refrDir = refract(-V, N, eta);
                if (length(refrDir) < 0.1f) refrDir = -V;
                float3 refrOrigin = worldPos - N * 0.025f;

                HitSurface refrHit;
                float3 refrCol;
                if (traceSecondaryRay(refrOrigin, refrDir, 36.0f, MASK_OPAQUE, tlas, instances, blocksAtlas, atlasSmp, refrHit)) {
                    refrCol = shadeSecondaryHit(refrHit, lightDir, directSunRad, skyAmbient, tlas, emitters, emitterCount, coloredLightsStr, false, u);
                    if (blockId == MAT_WATER) {
                        // Animated ray-traced underwater caustics on sunlit riverbed!
                        if (waterCausticsOn && luma(directSunRad) > 0.05f) {
                            float3 hitAbs = refrHit.worldRelPos + float3(u.cameraBlockPosAndFrame.xyz) + u.cameraPosFractAndTime.xyz;
                            float cVal = evalUnderwaterCaustics(hitAbs, lightDir, u.cameraPosFractAndTime.w);
                            float caustVis = traceSunVisibilityFast(refrHit.worldRelPos + refrHit.normal * 0.03f, lightDir, 48.0f, tlas);
                            refrCol += refrHit.albedoLin * directSunRad * (cVal * caustVis * exp(-refrHit.dist * 0.15f) * 0.65f);
                        }
                        // Physical Beer-Lambert turquoise depth absorption
                        float3 absorb = exp(-refrHit.dist * float3(0.24f, 0.075f, 0.042f));
                        float3 deepWater = float3(0.015f, 0.075f, 0.115f) * max(0.15f, luma(skyAmbient) * 2.2f);
                        refrCol = mix(deepWater, refrCol, absorb);
                    } else if (blockId == MAT_GLASS_STAINED) {
                        float3 glassTint = clamp(pow(diffuseAlbedo, float3(0.68f)) * 1.55f, float3(0.05f), float3(1.1f));
                        refrCol = mix(refrCol * glassTint, diffuseAlbedo * (skyAmbient + directSunRad * 0.25f), 0.10f);
                    } else if (blockId == MAT_ICE) {
                        refrCol = mix(refrCol * float3(0.72f, 0.88f, 1.0f), diffuseAlbedo * (skyAmbient + directSunRad * 0.3f), 0.30f);
                    }
                } else {
                    refrCol = (blockId == MAT_WATER)
                        ? float3(0.015f, 0.075f, 0.12f) * max(0.18f, luma(skyAmbient) * 2.5f)
                        : evalSky(refrDir, u, true) * ((blockId == MAT_GLASS_STAINED) ? clamp(pow(diffuseAlbedo, float3(0.68f)) * 1.45f, float3(0.05f), float3(1.1f)) : float3(0.95f));
                }

                float3 totalWater = mix(refrCol, reflCol, clamp(F, float3(0.04f), float3(0.96f)));
                totalWater = softClampRadiance(totalWater, 16.0f);
                outRadiance.write(float4(totalWater, 1.0f), gid);
                outSpecHitDist.write(float4(specHitDist, 0.0f, 0.0f, 0.0f), gid);
                return;
            }

            // ---- 2. OPAQUE & METALLIC SURFACES: FULL HARDWARE PATH TRACING ----
            float3 radiance = float3(0.0f);

            // 2a. Self-Emission (torches, lanterns, sea lanterns, soul lanterns, lava, redstone, froglights!)
            if (emissiveStr > 0.005f) {
                float4 em = resolveEmitterRgbi(blockId, 15u);
                float3 emitTint = (em.w > 0.0f)
                    ? mix(em.rgb, diffuseAlbedo + specF0, 0.30f)
                    : (diffuseAlbedo + specF0);
                radiance += emitTint * (emissiveStr * 1.35f);
            }

            // 2b. Hardware Ray-Traced Soft Area Sun / Moon Shadows + Colored Stained-Glass Transmission!
            float ndlSun = max(dot(N, lightDir), 0.0f);
            if (luma(directSunRad) > 0.001f && (ndlSun > 0.0f || blockId == MAT_FOLIAGE)) {
                float3 shadowTrans = float3(1.0f);
                if (hasTlas) {
                    float2 diskXi = rng.next2();
                    float diskR = sqrt(diskXi.x) * sunSoftness;
                    float diskA = 6.2831853f * diskXi.y;
                    float3 sT, sB;
                    buildOrthonormalBasis(lightDir, sT, sB);
                    float3 jitteredSun = normalize(lightDir + (sT * cos(diskA) + sB * sin(diskA)) * diskR);
                    shadowTrans = traceShadowTransmittance(rayOrigin, jitteredSun, 96.0f, tlas, instances, blocksAtlas, atlasSmp, true);
                }
                // Foliage subtle translucent subsurface scattering when backlit by sun!
                float diffTerm = ndlSun;
                if (blockId == MAT_FOLIAGE && ndlSun < 0.05f) {
                    diffTerm = max(0.0f, dot(-N, lightDir)) * 0.32f;
                }
                float3 directSpec = evalGgxSpecular(N, V, lightDir, roughness, specF0) * ndlSun;
                radiance += (diffuseAlbedo * (diffTerm * 0.31831f * 3.14159f) + directSpec) * directSunRad * shadowTrans;
            }

            // 2c. High-Efficiency RIS Colored Emissive Area Lighting (16 candidates -> 1 hardware shadow ray, denoised by MetalFX!)
            if (emitterCount > 0u && coloredLightsStr > 0.01f && camDist < 84.0f) {
                uint numCandidates = min(emitterCount, 16u);
                int bestIdx = -1;
                float weightSum = 0.0f;
                float bestTarget = 0.0f;

                for (uint c = 0u; c < numCandidates; c++) {
                    uint idx = (emitterCount <= 16u)
                        ? c
                        : uint(rng.next() * float(emitterCount)) % emitterCount;
                    RtEmitter em = emitters[idx];
                    float3 toL = em.posAndRadius.xyz - worldPos;
                    float d2 = dot(toL, toL);
                    if (d2 > 36.0f * 36.0f || d2 < 0.01f) continue;
                    float d = sqrt(d2);
                    float3 L = toL / d;
                    float ndl = max(dot(N, L), 0.0f);
                    if (blockId == MAT_FOLIAGE) ndl = max(ndl, 0.25f);
                    if (ndl <= 0.001f) continue;

                    float rangeFade = clamp(1.0f - d / 26.0f, 0.0f, 1.0f);
                    float atten = (rangeFade * rangeFade) / (d2 + 0.36f);
                    float targetPdf = em.colorAndIntensity.w * luma(em.colorAndIntensity.rgb) * atten * ndl;
                    if (targetPdf <= 1e-5f) continue;

                    weightSum += targetPdf;
                    if (rng.next() * weightSum < targetPdf) {
                        bestIdx = int(idx);
                        bestTarget = targetPdf;
                    }
                }

                if (bestIdx >= 0 && bestTarget > 1e-5f) {
                    RtEmitter win = emitters[bestIdx];
                    float2 xi = rng.next2() - 0.5f;
                    float3 jitter = float3(xi.x, (rng.next() - 0.5f), xi.y) * (win.posAndRadius.w * 0.9f);
                    float3 samplePos = win.posAndRadius.xyz + jitter;
                    float3 toSample = samplePos - worldPos;
                    float dist = length(toSample);
                    float3 L = toSample / max(dist, 0.01f);
                    float ndl = max(dot(N, L), 0.0f);
                    if (blockId == MAT_FOLIAGE) ndl = max(ndl, 0.25f);

                    float3 vis = float3(1.0f);
                    if (hasTlas && dist > 0.65f) {
                        vis = traceShadowTransmittance(rayOrigin, L, max(0.05f, dist - 0.52f), tlas, instances, blocksAtlas, atlasSmp, false);
                    }
                    if (max(vis.x, max(vis.y, vis.z)) > 0.005f) {
                        float rangeFade = clamp(1.0f - dist / 26.0f, 0.0f, 1.0f);
                        float atten = (rangeFade * rangeFade) / (dist * dist + 0.36f);
                        float sampleScale = float(emitterCount) / float(numCandidates);
                        float risWeight = min((weightSum / bestTarget) * sampleScale, 8.0f);
                        float3 lightRad = win.colorAndIntensity.rgb * (win.colorAndIntensity.w * atten * risWeight * coloredLightsStr * 0.58f);
                        float3 specE = evalGgxSpecular(N, V, L, roughness, specF0) * ndl;
                        radiance += (diffuseAlbedo * ndl + specE) * lightRad * vis;
                    }
                }
            }

            // 2d. 1-Bounce Hardware Ray-Traced Colored Global Illumination (Fast 1-hop opaque bounce, LOD > 56m!)
            if (giStrength > 0.01f) {
                if (hasTlas && camDist < 56.0f) {
                    float3 bounceDir = sampleCosineHemisphere(N, rng.next2());
                    HitSurface giHit;
                    float3 giRad;
                    if (traceDiffuseGiRay(rayOrigin, bounceDir, 24.0f, tlas, instances, blocksAtlas, atlasSmp, giHit)) {
                        giRad = shadeSecondaryHit(giHit, lightDir, directSunRad, skyAmbient, tlas, emitters, emitterCount, coloredLightsStr, true, u);
                        giRad = softClampRadiance(giRad, 9.0f);
                    } else {
                        giRad = evalSky(bounceDir, u, false);
                    }
                    radiance += diffuseAlbedo * giRad * (giStrength * 0.92f);
                } else {
                    // Distant terrain beyond 56m: hemisphere sky GI matching near-field exposure cleanly
                    float hemi = 0.35f + 0.65f * max(N.y, 0.0f);
                    radiance += diffuseAlbedo * skyAmbient * (hemi * (0.18f + 0.82f * skyLight01) * giStrength * 1.15f);
                }
            } else {
                radiance += diffuseAlbedo * skyAmbient * (0.25f + 0.75f * skyLight01);
            }

            // 2e. True 360-Degree Hardware Ray-Traced Specular / Mirror Reflections (Metals, Gems, Polished, Rain Puddles)
            bool traceSpec = hasTlas && camDist < 68.0f && (metallic > 0.05f || roughness <= maxReflRough);
            if (traceSpec) {
                float3 H = (roughness < 0.05f) ? N : sampleGgxHalfVector(N, roughness, rng.next2());
                float3 reflDir = reflect(-V, H);
                if (dot(reflDir, N) > 0.01f) {
                    float3 F = fresnelSchlick(max(dot(V, H), 0.0f), specF0);
                    float roughFade = (metallic > 0.05f)
                        ? 1.0f
                        : smoothstep(maxReflRough, max(0.05f, maxReflRough * 0.55f), roughness);
                    HitSurface specHit;
                    float3 reflRad;
                    if (traceSecondaryRay(rayOrigin, reflDir, 64.0f, MASK_OPAQUE, tlas, instances, blocksAtlas, atlasSmp, specHit)) {
                        reflRad = shadeSecondaryHit(specHit, lightDir, directSunRad, skyAmbient, tlas, emitters, emitterCount, coloredLightsStr, false, u);
                        specHitDist = specHit.dist;
                    } else {
                        reflRad = evalSky(reflDir, u, roughness < 0.16f);
                        specHitDist = 64.0f;
                    }
                    reflRad = softClampRadiance(reflRad, 14.0f);
                    radiance += reflRad * F * roughFade;
                }
            }

            // Subtle Night Vision / cave minimum visibility floor
            if (u.envFlags.z > 0.01f) {
                radiance += diffuseAlbedo * (0.35f * u.envFlags.z);
            } else if (blockLight01 > 0.05f && emitterCount == 0u) {
                // Safe fallback if no emitters extracted yet on very first chunk-load frame
                radiance += diffuseAlbedo * float3(1.0f, 0.70f, 0.36f) * (blockLight01 * blockLight01 * 0.65f);
            }

            radiance = softClampRadiance(max(radiance, float3(0.0f)), 24.0f);
            outRadiance.write(float4(radiance, 1.0f), gid);
            outSpecHitDist.write(float4(specHitDist, 0.0f, 0.0f, 0.0f), gid);
        }
        """;

    /**
     * Fallback spatio-temporal joint-bilateral denoiser for macOS 14-15 (Metal 3.2) when hardware
     * {@code MTLFXTemporalDenoisedScaler} is unavailable.
     */
    public static final String FALLBACK_DENOISE_MSL = COMMON_MSL + """

        kernel void rt_denoise_fallback(
            constant RtFrameUniforms &u                    [[buffer(0)]],
            texture2d<float, access::read>  currRad        [[texture(0)]],
            texture2d<float, access::sample> prevRad       [[texture(1)]],
            texture2d<float, access::read>  gNormal        [[texture(2)]],
            texture2d<float, access::read>  gDepth         [[texture(3)]],
            texture2d<float, access::read>  gMotion        [[texture(4)]],
            texture2d<float, access::read>  gReactive      [[texture(5)]],
            texture2d<float, access::write> outDenoised    [[texture(6)]],
            sampler linSmp                                 [[sampler(0)]],
            uint2 gid [[thread_position_in_grid]]
        ) {
            uint W = uint(u.resolutionAndNearFar.x);
            uint H = uint(u.resolutionAndNearFar.y);
            if (gid.x >= W || gid.y >= H) return;

            float3 center = currRad.read(gid).rgb;
            float cDepth = gDepth.read(gid).r;
            if (cDepth >= 0.99995f) {
                outDenoised.write(float4(center, 1.0f), gid);
                return;
            }
            float3 cNorm = gNormal.read(gid).xyz;

            // 3x3 edge-preserving joint-bilateral spatial filter
            float3 sum = center * 1.5f;
            float wSum = 1.5f;
            float3 minBox = center;
            float3 maxBox = center;
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int2 p = clamp(int2(gid) + int2(dx, dy), int2(0), int2(W - 1, H - 1));
                    float3 sCol = currRad.read(uint2(p)).rgb;
                    float sDepth = gDepth.read(uint2(p)).r;
                    float3 sNorm = gNormal.read(uint2(p)).xyz;
                    minBox = min(minBox, sCol);
                    maxBox = max(maxBox, sCol);
                    float wd = exp(-abs(sDepth - cDepth) * 180.0f);
                    float wn = pow(max(dot(cNorm, sNorm), 0.0f), 16.0f);
                    float w = wd * wn;
                    sum += sCol * w;
                    wSum += w;
                }
            }
            float3 spatial = sum / max(wSum, 1e-4f);

            // Temporal reprojection with neighborhood clamp
            float3 finalCol = spatial;
            if (u.cameraDeltaAndReset.w < 0.5f) {
                float2 mv = gMotion.read(gid).xy;
                float2 prevPx = float2(gid) + 0.5f + mv;
                float2 prevUv = prevPx / u.resolutionAndNearFar.xy;
                if (prevUv.x > 0.0f && prevUv.x < 1.0f && prevUv.y > 0.0f && prevUv.y < 1.0f) {
                    float3 hist = prevRad.sample(linSmp, prevUv).rgb;
                    float3 clampedHist = clamp(hist, minBox * 0.85f, maxBox * 1.18f + 0.04f);
                    float react = gReactive.read(gid).r;
                    float alpha = mix(0.86f, 0.25f, clamp(react, 0.0f, 1.0f));
                    finalCol = mix(spatial, clampedHist, alpha);
                }
            }
            outDenoised.write(float4(max(finalCol, float3(0.0f)), 1.0f), gid);
        }
        """;

    /**
     * Shaded translucent world overlay (particles, rain, beacon beams, outlines) and first-person hand
     * renderer outputting linear HDR into {@code handOverlayTex} for crisp pre-bloom compositing.
     */
    public static final String HAND_OVERLAY_MSL = COMMON_MSL + """

        struct OverlayDrawUniforms {
            float4x4 drawModelView;
            float4x4 drawProj;
            float4x4 drawTexMat;
            float4 entityColor;
            float4 flags; // x=emissiveBoost, y=isHand, z=unlitFlag, w=alphaScale
        };

        struct OverlayIn {
            float4 pos      [[attribute(0)]];
            float4 color    [[attribute(1)]];
            float4 uv0      [[attribute(2)]];
            float4 uv1      [[attribute(3)]];
            float3 normal   [[attribute(4)]];
        };

        struct OverlayVarying {
            float4 pos [[position]];
            float3 worldNormal;
            float4 color;
            float2 uv;
            float2 lm01;
        };

        vertex OverlayVarying rt_overlay_vert(
            OverlayIn in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            constant OverlayDrawUniforms &d [[buffer(1)]]
        ) {
            float4 viewPos = d.drawModelView * float4(in.pos.xyz, 1.0f);
            float3 viewN = normalize((d.drawModelView * float4(in.normal, 0.0f)).xyz);
            float3 worldN = normalize((u.invViewMat * float4(viewN, 0.0f)).xyz);

            OverlayVarying o;
            o.pos = d.drawProj * viewPos;
            o.worldNormal = any(isnan(worldN)) ? float3(0.0f, 1.0f, 0.0f) : worldN;
            o.color = in.color;
            o.uv = (d.drawTexMat * float4(in.uv0.xy, 0.0f, 1.0f)).xy;
            o.lm01 = clamp(in.uv1.xy * (1.0f / 240.0f), float2(0.0f), float2(1.0f));
            return o;
        }

        fragment float4 rt_overlay_frag(
            OverlayVarying in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            constant OverlayDrawUniforms &d [[buffer(1)]],
            texture2d<float> tex0 [[texture(0)]],
            sampler smp0 [[sampler(0)]]
        ) {
            float4 t = tex0.sample(smp0, in.uv) * in.color;
            if (t.a < 0.01f) discard_fragment();
            float3 srgb = mix(t.rgb, d.entityColor.rgb, clamp(d.entityColor.a, 0.0f, 1.0f));
            float3 lin = srgbToLinear(srgb);

            if (d.flags.z > 0.5f) {
                // Unlit (lines, beacon beams, lightning, glint)
                return float4(lin * max(1.0f, d.flags.x), t.a * d.flags.w);
            }

            float3 sunDir = normalize(u.sunDirAndElev.xyz);
            float3 moonDir = normalize(u.moonDirAndPhase.xyz);
            bool isDay = (sunDir.y > -0.04f);
            float3 lDir = isDay ? sunDir : moonDir;
            float dayF = smoothstep(-0.08f, 0.16f, sunDir.y);

            float3 n = normalize(in.worldNormal);
            float ndl = max(dot(n, lDir), 0.0f);
            float3 sunLight = isDay
                ? mix(float3(1.0f, 0.50f, 0.22f), float3(1.0f, 0.96f, 0.90f), smoothstep(0.0f, 0.3f, sunDir.y)) * (2.2f * dayF * (1.0f - u.skyColorAndRain.w * 0.65f))
                : float3(0.16f, 0.24f, 0.44f) * 0.45f;
            float3 skyAmb = mix(float3(0.014f, 0.022f, 0.044f), float3(0.28f, 0.40f, 0.62f), dayF) * (0.20f + 0.80f * in.lm01.y);
            float3 blockAmb = float3(1.0f, 0.68f, 0.34f) * (in.lm01.x * in.lm01.x * 1.15f);
            float3 heldGlow = u.heldLightInfo.xyz * (u.heldLightInfo.w * 0.14f);

            float3 lit = lin * (sunLight * ndl * (0.35f + 0.65f * in.lm01.y) + skyAmb + blockAmb + heldGlow);
            if (d.flags.x > 0.01f) {
                lit += lin * d.flags.x;
            }
            return float4(lit, t.a * d.flags.w);
        }
        """;

    /**
     * Separable half-resolution HDR bloom + AgX filmic tone mapping + underwater/aerial fog + final composite.
     */
    public static final String POST_COMPOSITE_MSL = COMMON_MSL + """

        struct FsOut {
            float4 pos [[position]];
            float2 uv;
        };

        struct DepthOut {
            float depth [[depth(any)]];
        };

        vertex FsOut rt_fs_vert(uint vid [[vertex_id]]) {
            float2 uv = float2((vid << 1u) & 2u, vid & 2u);
            FsOut o;
            o.pos = float4(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f, 0.0f, 1.0f);
            o.uv = uv;
            return o;
        }

        fragment DepthOut rt_depth_blit_frag(
            FsOut in [[stage_in]],
            texture2d<float> srcDepth [[texture(0)]],
            sampler nearSmp [[sampler(0)]]
        ) {
            DepthOut o;
            o.depth = srcDepth.sample(nearSmp, in.uv).r;
            return o;
        }

        // Pass 1: Extract bright HDR highlights + horizontal 9-tap Gaussian blur
        struct FgGuideOut {
            float2 motion [[color(0)]];
            float depth [[depth(any)]];
        };

        // Flips gDepth & gMotion vertically (+ negates mv.y) into OpenGL bottom-up orientation
        // matching sceneColor so Apple MTLFXFrameInterpolator (FrameGen 2x) stays 100% aligned!
        fragment FgGuideOut rt_fg_flip_guides(
            FsOut in [[stage_in]],
            texture2d<float> srcDepth [[texture(0)]],
            texture2d<float> srcMotion [[texture(1)]],
            sampler nearSmp [[sampler(0)]]
        ) {
            float2 flipUv = float2(in.uv.x, 1.0f - in.uv.y);
            float2 mv = srcMotion.sample(nearSmp, flipUv).xy;
            FgGuideOut o;
            o.motion = float2(mv.x, -mv.y);
            o.depth = srcDepth.sample(nearSmp, flipUv).r;
            return o;
        }

        fragment float4 rt_bloom_extract_h(
            FsOut in [[stage_in]],
            texture2d<float> hdrTex [[texture(0)]],
            texture2d<float> overlayTex [[texture(1)]],
            sampler linSmp [[sampler(0)]]
        ) {
            float2 invSize = 1.0f / max(float2(hdrTex.get_width(), hdrTex.get_height()), float2(1.0f));
            const float weights[5] = { 0.227027f, 0.1945946f, 0.1216216f, 0.054054f, 0.016216f };
            float3 sum = float3(0.0f);
            for (int i = -4; i <= 4; i++) {
                float2 sUv = clamp(in.uv + float2(float(i) * invSize.x * 2.2f, 0.0f), float2(0.001f), float2(0.999f));
                float3 h = hdrTex.sample(linSmp, sUv).rgb;
                float4 ov = overlayTex.sample(linSmp, sUv);
                float3 c = mix(h, ov.rgb, clamp(ov.a, 0.0f, 1.0f));
                float l = luma(c);
                float knee = max(0.0f, l - 1.05f);
                float3 b = c * (knee / max(l, 1e-4f));
                sum += min(b, float3(8.0f)) * weights[abs(i)];
            }
            return float4(sum, 1.0f);
        }

        // Pass 2: Vertical 9-tap Gaussian blur
        fragment float4 rt_bloom_v(
            FsOut in [[stage_in]],
            texture2d<float> bloomH [[texture(0)]],
            sampler linSmp [[sampler(0)]]
        ) {
            float2 invSize = 1.0f / max(float2(bloomH.get_width(), bloomH.get_height()), float2(1.0f));
            const float weights[5] = { 0.227027f, 0.1945946f, 0.1216216f, 0.054054f, 0.016216f };
            float3 sum = float3(0.0f);
            for (int i = -4; i <= 4; i++) {
                float2 sUv = clamp(in.uv + float2(0.0f, float(i) * invSize.y * 2.2f), float2(0.001f), float2(0.999f));
                sum += bloomH.sample(linSmp, sUv).rgb * weights[abs(i)];
            }
            return float4(sum, 1.0f);
        }

        // Clean AgX-inspired filmic tonemapper: preserves vivid colored lights & sky gradients without hue twist!
        inline float3 agxDefaultContrastApprox(float3 x) {
            float3 x2 = x * x;
            float3 x4 = x2 * x2;
            return + 15.5f     * x4 * x2
                   - 40.14f    * x4 * x
                   + 31.96f    * x4
                   - 6.868f    * x2 * x
                   + 0.4298f   * x2
                   + 0.1191f   * x
                   - 0.00232f;
        }

        inline float3 agxTonemap(float3 val) {
            const float3x3 agxMat = float3x3(
                float3(0.842479062253094f,  0.0423282422610123f, 0.0423756549057051f),
                float3(0.0784335999999992f, 0.878468636469772f,  0.0784336f),
                float3(0.0792237451477643f, 0.0791661274605434f, 0.879142973793104f)
            );
            const float3x3 agxMatInv = float3x3(
                float3( 1.19687900512017f,   -0.0528968517574562f, -0.0529716355144438f),
                float3(-0.0980208811401368f,  1.15190312990417f,   -0.0980434501171241f),
                float3(-0.0990297440797205f, -0.0989611768448433f,  1.15107367264116f)
            );
            const float minEv = -12.47393f;
            const float maxEv = 4.026069f;
            val = agxMat * max(val, float3(1e-6f));
            val = clamp(log2(val), float3(minEv), float3(maxEv));
            val = (val - minEv) / (maxEv - minEv);
            val = agxDefaultContrastApprox(val);
            val = agxMatInv * val;
            return clamp(val, float3(0.0f), float3(1.0f));
        }

        fragment float4 rt_post_final(
            FsOut in [[stage_in]],
            constant RtFrameUniforms &u [[buffer(0)]],
            texture2d<float> denoisedHdr [[texture(0)]],
            texture2d<float> bloomTex [[texture(1)]],
            texture2d<float> overlayTex [[texture(2)]],
            texture2d<float> gDepth [[texture(3)]],
            sampler linSmp [[sampler(0)]],
            sampler nearSmp [[sampler(1)]]
        ) {
            // Minecraft's mainRenderTarget (sceneColor) is OpenGL-oriented (row 0 = visual bottom;
            // rhodium_present_blit flips Y when presenting to CAMetalDrawable). Flip sampleUv vertically here
            // so all internal RT / MetalFX Denoiser passes stay 100% native Metal top-down!
            float2 sampleUv = float2(in.uv.x, 1.0f - in.uv.y);
            float3 hdr = max(denoisedHdr.sample(linSmp, sampleUv).rgb, float3(0.0f));
            float depth = gDepth.sample(nearSmp, sampleUv).r;

            // Distance aerial perspective haze & underwater absorption
            if (depth < 0.99995f) {
                float2 ndc = float2(sampleUv.x * 2.0f - 1.0f, 1.0f - sampleUv.y * 2.0f);
                float4 wH = u.invViewProjMat * float4(ndc.x, ndc.y, depth, 1.0f);
                float dist = length(wH.xyz / max(abs(wH.w), 1e-5f));

                if (u.envFlags.y > 0.5f && u.envFlags.y < 1.5f) {
                    // Camera submerged in water
                    float wf = 1.0f - exp(-dist * 0.075f);
                    float3 uCol = float3(0.025f, 0.14f, 0.21f) * max(0.25f, luma(u.skyColorAndRain.xyz) * 2.0f);
                    hdr = mix(hdr * float3(0.74f, 0.94f, 1.04f), uCol, clamp(wf, 0.0f, 0.88f));
                } else {
                    float farDist = max(48.0f, u.resolutionAndNearFar.w);
                    float fogRatio = clamp(dist / farDist, 0.0f, 1.0f);
                    float fogF = (1.0f - exp(-fogRatio * fogRatio * mix(0.85f, 2.2f, u.skyColorAndRain.w))) * 0.58f;
                    float3 fogCol = mix(u.fogColorAndWetness.xyz, u.skyColorAndRain.xyz, 0.40f);
                    hdr = mix(hdr, fogCol, clamp(fogF, 0.0f, 0.72f));
                }
            }

            // Composite razor-sharp world particles, weather, and first-person hand BEFORE bloom & tonemap
            float4 ov = overlayTex.sample(linSmp, sampleUv);
            hdr = mix(hdr, ov.rgb, clamp(ov.a, 0.0f, 1.0f));

            // Add HDR Bloom
            float3 bloom = max(bloomTex.sample(linSmp, sampleUv).rgb, float3(0.0f));
            hdr += bloom * u.rtOptions2.y;

            // Exposure & AgX Filmic Tone Mapping
            hdr *= u.rtOptions2.x;
            float3 srgb = agxTonemap(hdr);

            // Subtle AgX punch/vibrance polish
            float l = luma(srgb);
            float sat = max(srgb.r, max(srgb.g, srgb.b)) - min(srgb.r, min(srgb.g, srgb.b));
            srgb = mix(float3(l), srgb, 1.0f + 0.14f * (1.0f - sat));

            // Fine 8-bit dither to prevent any banding in twilight skies
            float dither = (hash21(in.pos.xy + float(u.cameraBlockPosAndFrame.w & 63)) - 0.5f) / 255.0f;
            return float4(clamp(srgb + dither, float3(0.0f), float3(1.0f)), 1.0f);
        }
        """;
}
