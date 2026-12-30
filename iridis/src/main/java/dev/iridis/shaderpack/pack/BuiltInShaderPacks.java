package dev.iridis.shaderpack.pack;

import dev.iridis.shaderpack.rt.RtMaterialTable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Clean-room Apache-2.0 built-in shaderpacks bundled with Iridis:
 * <ul>
 *   <li>{@link #RT_ID} — Native Apple Metal 4.0 Hardware Ray Tracing ({@code MTLAccelerationStructure}
 *       + {@code MTL4FXTemporalDenoisedScaler}) delivering RTX-style colored GI, emissive area
 *       lighting, stained-glass colored shadows, and true 3D reflections.</li>
 *   <li>{@link #ENHANCED_ID} — Lightweight post-processing pack for instant zero-config testing.</li>
 * </ul>
 */
public final class BuiltInShaderPacks {
    public static final String RT_ID = "(internal) Iridis RT — Metal 4 Ray Tracing";
    public static final String ENHANCED_ID = "(internal) Iridis Enhanced";

    private BuiltInShaderPacks() {}

    public static boolean isRtPack(ShaderPack pack) {
        return pack != null && RT_ID.equals(pack.name());
    }

    public static ShaderPack createRtPack() {
        Map<String, String> files = new LinkedHashMap<>();

        files.put("shaders/block.properties", RtMaterialTable.generateBlockProperties());
        files.put("shaders/item.properties", """
            # Held item colored light IDs for Iridis RT
            item.200 = minecraft:torch minecraft:campfire
            item.201 = minecraft:lantern minecraft:jack_o_lantern
            item.202 = minecraft:soul_torch minecraft:soul_lantern minecraft:soul_campfire
            item.203 = minecraft:sea_lantern minecraft:conduit
            item.204 = minecraft:glowstone minecraft:shroomlight
            item.205 = minecraft:lava_bucket minecraft:magma_block minecraft:blaze_rod
            item.206 = minecraft:redstone_torch minecraft:redstone_block
            item.208 = minecraft:ochre_froglight
            item.209 = minecraft:verdant_froglight
            item.210 = minecraft:pearlescent_froglight
            item.211 = minecraft:beacon minecraft:end_rod
            item.212 = minecraft:amethyst_shard minecraft:amethyst_cluster minecraft:crying_obsidian
            item.213 = minecraft:copper_bulb
            """);

        files.put("shaders/shaders.properties", """
            # Iridis RT — Native Apple Silicon Metal 4.0 Hardware Ray Tracing (Apache-2.0)
            profile.ULTRA_RTX=RT_GI_STRENGTH=1.35 RT_COLORED_LIGHTS_STRENGTH=1.35 RT_REFLECTION_MAX_ROUGHNESS=0.55 RT_RADIUS_CHUNKS=8 RT_SUN_SOFTNESS=0.028 RT_WATER_CAUSTICS RT_AUTO_PBR
            profile.BALANCED=RT_GI_STRENGTH=1.15 RT_COLORED_LIGHTS_STRENGTH=1.20 RT_REFLECTION_MAX_ROUGHNESS=0.35 RT_RADIUS_CHUNKS=6 RT_SUN_SOFTNESS=0.024 RT_WATER_CAUSTICS RT_AUTO_PBR
            profile.PERFORMANCE=RT_GI_STRENGTH=0.95 RT_COLORED_LIGHTS_STRENGTH=1.05 RT_REFLECTION_MAX_ROUGHNESS=0.26 RT_RADIUS_CHUNKS=5 RT_SUN_SOFTNESS=0.020 !RT_WATER_CAUSTICS RT_AUTO_PBR
            """);

        // Declarative options file parsed by ShaderPack so IridisShaderOptionsScreen exposes live RT tuning!
        files.put("shaders/final.fsh", """
            #version 120
            #define RT_AUTO_PBR // Automatic RTX-style metallic/roughness materials for Vanilla blocks
            #define RT_WATER_CAUSTICS // Ray-traced animated underwater caustics and refraction
            #define RT_GI_STRENGTH 1.15 // [0.00 0.50 0.85 1.00 1.15 1.35 1.60]
            #define RT_COLORED_LIGHTS_STRENGTH 1.20 // [0.00 0.50 0.85 1.05 1.20 1.35 1.60]
            #define RT_REFLECTION_MAX_ROUGHNESS 0.35 // [0.15 0.26 0.35 0.55 0.75]
            #define RT_RADIUS_CHUNKS 6 // [4 5 6 8 10]
            #define RT_SUN_SOFTNESS 0.024 // [0.005 0.015 0.024 0.040 0.060]
            #define RT_EXPOSURE 1.12 // [0.80 0.95 1.05 1.12 1.25 1.40]
            #define RT_BLOOM_STRENGTH 0.24 // [0.00 0.12 0.24 0.38 0.55]

            uniform sampler2D colortex0;
            varying vec2 texcoord;
            void main() {
                gl_FragColor = texture2D(colortex0, texcoord);
            }
            """);

        files.put("shaders/lang/en_us.lang", """
            profile.ULTRA_RTX=Ultra RTX
            profile.BALANCED=Balanced (Default)
            profile.PERFORMANCE=Performance
            option.RT_AUTO_PBR=Vanilla Auto-PBR Materials
            option.RT_AUTO_PBR.comment=Automatically assigns physically-based metal, gem, glass, water, and rain-puddle materials to vanilla blocks.
            option.RT_WATER_CAUSTICS=Ray-Traced Water Caustics
            option.RT_WATER_CAUSTICS.comment=Computes animated refracted sunlight caustics on underwater terrain.
            option.RT_GI_STRENGTH=Colored Global Illumination
            option.RT_GI_STRENGTH.comment=Intensity of 1-bounce hardware ray-traced colored light bounce.
            option.RT_COLORED_LIGHTS_STRENGTH=Colored Block Lights
            option.RT_COLORED_LIGHTS_STRENGTH.comment=Intensity of hardware ray-traced colored shadows and glow from torches, lanterns, lava, redstone, and froglights.
            option.RT_REFLECTION_MAX_ROUGHNESS=Reflection Roughness Cutoff
            option.RT_REFLECTION_MAX_ROUGHNESS.comment=Maximum roughness for glossy ray-traced reflections (higher reflects more matte blocks).
            option.RT_RADIUS_CHUNKS=Ray Tracing Radius (Chunks)
            option.RT_RADIUS_CHUNKS.comment=360-degree TLAS chunk radius around the player for reflections, shadows, and GI.
            option.RT_SUN_SOFTNESS=Sun Shadow Softness
            option.RT_SUN_SOFTNESS.comment=Angular radius of the sun/moon area light (controls shadow penumbra softness).
            option.RT_EXPOSURE=Exposure
            option.RT_EXPOSURE.comment=Overall AgX filmic brightness multiplier.
            option.RT_BLOOM_STRENGTH=HDR Bloom Intensity
            option.RT_BLOOM_STRENGTH.comment=Soft glow around emissive blocks, stained glass sunbeams, and specular highlights.
            """);

        files.put("shaders/lang/de_de.lang", """
            profile.ULTRA_RTX=Ultra RTX
            profile.BALANCED=Ausgewogen (Standard)
            profile.PERFORMANCE=Performance
            option.RT_AUTO_PBR=Vanilla Auto-PBR Materialien
            option.RT_AUTO_PBR.comment=Weist Vanilla-Blöcken automatisch physikalische Metall-, Edelstein-, Glas-, Wasser- und Pfützen-Materialien zu.
            option.RT_WATER_CAUSTICS=Ray-Traced Wasser-Kaustiken
            option.RT_WATER_CAUSTICS.comment=Berechnet animierte gebrochene Sonnenlicht-Kaustiken auf Unterwasser-Böden.
            option.RT_GI_STRENGTH=Farbige Globale Beleuchtung (GI)
            option.RT_GI_STRENGTH.comment=Stärke der farbigen Hardware-Raytracing-Lichtreflexion (1-Bounce GI).
            option.RT_COLORED_LIGHTS_STRENGTH=Farbige Block-Lichter
            option.RT_COLORED_LIGHTS_STRENGTH.comment=Stärke farbiger Hardware-RT-Schatten & Lichter von Fackeln, Laternen, Lava, Redstone und Froschlichtern.
            option.RT_REFLECTION_MAX_ROUGHNESS=Reflexions-Rauheitsgrenze
            option.RT_REFLECTION_MAX_ROUGHNESS.comment=Maximale Rauheit für Ray-Traced-Reflexionen (höhere Werte spiegeln auch mattere Blöcke).
            option.RT_RADIUS_CHUNKS=Raytracing-Radius (Chunks)
            option.RT_RADIUS_CHUNKS.comment=360°-TLAS-Radius in Chunks rund um den Spieler für Schatten, Reflexionen und GI.
            option.RT_SUN_SOFTNESS=Sonnenschatten-Weichheit
            option.RT_SUN_SOFTNESS.comment=Winkelradius der Sonne/Mond-Flächenlichtquelle für weiche Halbschatten.
            option.RT_EXPOSURE=Belichtung
            option.RT_EXPOSURE.comment=Gesamthelligkeit vor dem AgX-Filmic-Tonemapping.
            option.RT_BLOOM_STRENGTH=HDR-Bloom-Stärke
            option.RT_BLOOM_STRENGTH.comment=Weiches Leuchten um Lichtblöcke, Buntglas-Strahlen und Spiegelglanz.
            """);

        return ShaderPack.fromInMemoryFiles(RT_ID, null, files);
    }

    public static ShaderPack createEnhancedPack() {
        Map<String, String> files = new LinkedHashMap<>();

        files.put("shaders/shaders.properties", """
            # Iridis Built-in: Apple Silicon Enhanced Shaderpack (Apache-2.0)
            profile.HIGH=BLOOM_STRENGTH=0.28 ATMOSPHERIC_FOG ACES_TONEMAP SUN_WARMTH=0.35
            profile.MEDIUM=BLOOM_STRENGTH=0.18 ATMOSPHERIC_FOG ACES_TONEMAP SUN_WARMTH=0.25
            profile.LOW=BLOOM_STRENGTH=0.0 !ATMOSPHERIC_FOG ACES_TONEMAP SUN_WARMTH=0.15
            """);

        String sharedFullscreenVert = """
            #version 120
            varying vec2 texcoord;
            void main() {
                gl_Position = ftransform();
                texcoord = gl_MultiTexCoord0.st;
            }
            """;

        files.put("shaders/composite.vsh", sharedFullscreenVert);
        files.put("shaders/composite.fsh", """
            #version 120
            const int colortex0Format = RGBA16F;
            const int colortex1Format = RGBA16F;

            #define ATMOSPHERIC_FOG // Enable depth-based aerial perspective haze
            #define SUN_WARMTH 0.30 // [0.00 0.15 0.30 0.45 0.60]
            #define BLOOM_THRESHOLD 0.82 // [0.65 0.75 0.82 0.90 1.00]
            #define SSAO_STRENGTH 0.25 // [0.00 0.15 0.25 0.40]

            uniform sampler2D colortex0;
            uniform sampler2D colortex2;
            uniform sampler2D depthtex0;
            uniform sampler2D noisetex;
            uniform mat4 gbufferProjectionInverse;
            uniform vec3 sunPosition;
            uniform vec3 fogColor;
            uniform vec3 skyColor;
            uniform float viewWidth;
            uniform float viewHeight;
            uniform float near;
            uniform float far;
            uniform float rainStrength;
            uniform float sunAngle;
            uniform int isEyeInWater;

            varying vec2 texcoord;

            float linearizeDepth(float d) {
                float z = d;
                return (near * far) / max(far - z * (far - near), 0.0001);
            }

            void main() {
                vec4 scene = texture2D(colortex0, texcoord);
                vec3 color = pow(max(scene.rgb, vec3(0.0)), vec3(2.2));
                float depth = texture2D(depthtex0, texcoord).r;
                bool isSky = depth >= 0.9999;

                if (!isSky) {
                    vec3 normal = normalize(texture2D(colortex2, texcoord).rgb * 2.0 - 1.0);
                    vec3 sunDir = normalize(sunPosition);
                    float ndotl = clamp(dot(normal, sunDir), -1.0, 1.0);

                    // Golden hour factor peaks around sunrise (sunAngle ~ 0.0) and sunset (sunAngle ~ 0.5).
                    float dayFactor = clamp(sin(sunAngle * 3.14159265), 0.0, 1.0);
                    float goldenHour = pow(clamp(1.0 - abs(dayFactor - 0.22) * 3.5, 0.0, 1.0), 1.5);
                    float sunStrength = (1.0 - rainStrength * 0.75) * clamp(dayFactor * 2.2, 0.0, 1.0);

                    // Directional sun warmth + cool sky ambient bounce
                    vec3 sunTint = mix(vec3(1.05, 1.00, 0.94), vec3(1.28, 0.86, 0.56), goldenHour);
                    vec3 shadeTint = mix(vec3(0.88, 0.94, 1.06), vec3(0.84, 0.90, 1.04), dayFactor);
                    float lightMix = clamp(ndotl * 0.5 + 0.5, 0.0, 1.0);
                    vec3 lighting = mix(shadeTint, sunTint, lightMix);
                    color *= mix(vec3(1.0), lighting, SUN_WARMTH * sunStrength);

                    // Subtle depth-based screen-space contact darkening (fast 4-tap depth AO)
                    if (SSAO_STRENGTH > 0.001) {
                        vec2 texel = vec2(2.0 / max(viewWidth, 1.0), 2.0 / max(viewHeight, 1.0));
                        float lin0 = linearizeDepth(depth);
                        float occ = 0.0;
                        float d1 = linearizeDepth(texture2D(depthtex0, texcoord + vec2(texel.x, 0.0)).r);
                        float d2 = linearizeDepth(texture2D(depthtex0, texcoord - vec2(texel.x, 0.0)).r);
                        float d3 = linearizeDepth(texture2D(depthtex0, texcoord + vec2(0.0, texel.y)).r);
                        float d4 = linearizeDepth(texture2D(depthtex0, texcoord - vec2(0.0, texel.y)).r);
                        occ += clamp((lin0 - d1) * 1.4, 0.0, 1.0) * step(abs(lin0 - d1), 1.5);
                        occ += clamp((lin0 - d2) * 1.4, 0.0, 1.0) * step(abs(lin0 - d2), 1.5);
                        occ += clamp((lin0 - d3) * 1.4, 0.0, 1.0) * step(abs(lin0 - d3), 1.5);
                        occ += clamp((lin0 - d4) * 1.4, 0.0, 1.0) * step(abs(lin0 - d4), 1.5);
                        color *= 1.0 - (occ * 0.25) * SSAO_STRENGTH;
                    }

                    // Depth-aware atmospheric aerial perspective fog
                    #ifdef ATMOSPHERIC_FOG
                    float linDepth = linearizeDepth(depth);
                    float fogDist = clamp(linDepth / max(far * 0.95, 32.0), 0.0, 1.0);
                    float fogFactor = 1.0 - exp(-fogDist * fogDist * mix(1.15, 2.4, rainStrength));
                    vec3 hazeColor = pow(max(mix(fogColor, skyColor, 0.35), vec3(0.02)), vec3(2.2));
                    hazeColor *= mix(vec3(1.0), vec3(1.22, 0.92, 0.72), goldenHour * 0.65);
                    color = mix(color, hazeColor, clamp(fogFactor * 0.62, 0.0, 0.85));
                    #endif
                }

                // Underwater absorption tint when camera is submerged
                if (isEyeInWater == 1) {
                    float linDepth = linearizeDepth(depth);
                    float waterFade = clamp(linDepth / 28.0, 0.0, 0.75);
                    color = mix(color * vec3(0.74, 0.94, 1.05), vec3(0.04, 0.16, 0.24), waterFade);
                }

                // Extract bright highlights for bloom pass in colortex1
                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float knee = max(0.0, luma - BLOOM_THRESHOLD);
                vec3 bloom = color * (knee / max(luma, 0.0001));

                /* DRAWBUFFERS:01 */
                gl_FragData[0] = vec4(color, 1.0);
                gl_FragData[1] = vec4(bloom, 1.0);
            }
            """);

        files.put("shaders/composite1.vsh", sharedFullscreenVert);
        files.put("shaders/composite1.fsh", """
            #version 120
            uniform sampler2D colortex1;
            uniform float viewWidth;
            uniform float viewHeight;

            varying vec2 texcoord;

            void main() {
                vec2 step1 = vec2(2.5 / max(viewWidth, 1.0), 2.5 / max(viewHeight, 1.0));
                vec2 step2 = step1 * 2.4;

                vec3 sum = texture2D(colortex1, texcoord).rgb * 0.24;
                sum += texture2D(colortex1, texcoord + vec2( step1.x,  step1.y)).rgb * 0.11;
                sum += texture2D(colortex1, texcoord + vec2(-step1.x,  step1.y)).rgb * 0.11;
                sum += texture2D(colortex1, texcoord + vec2( step1.x, -step1.y)).rgb * 0.11;
                sum += texture2D(colortex1, texcoord + vec2(-step1.x, -step1.y)).rgb * 0.11;

                sum += texture2D(colortex1, texcoord + vec2( step2.x,  0.0)).rgb * 0.08;
                sum += texture2D(colortex1, texcoord + vec2(-step2.x,  0.0)).rgb * 0.08;
                sum += texture2D(colortex1, texcoord + vec2( 0.0,  step2.y)).rgb * 0.08;
                sum += texture2D(colortex1, texcoord + vec2( 0.0, -step2.y)).rgb * 0.08;

                /* DRAWBUFFERS:1 */
                gl_FragData[0] = vec4(sum, 1.0);
            }
            """);

        files.put("shaders/final.vsh", sharedFullscreenVert);
        files.put("shaders/final.fsh", """
            #version 120
            #define ACES_TONEMAP // Filmic ACES highlight rolloff
            #define BLOOM_STRENGTH 0.26 // [0.00 0.12 0.26 0.40 0.60]
            #define EXPOSURE 1.08 // [0.85 0.95 1.00 1.08 1.20 1.35]
            #define VIBRANCE 0.16 // [0.00 0.08 0.16 0.28 0.40]
            #define VIGNETTE // Subtle cinematic corner vignette

            uniform sampler2D colortex0;
            uniform sampler2D colortex1;
            uniform sampler2D noisetex;
            uniform float viewWidth;
            uniform float viewHeight;

            varying vec2 texcoord;

            vec3 acesFilmic(vec3 x) {
                const float a = 2.51;
                const float b = 0.03;
                const float c = 2.43;
                const float d = 0.59;
                const float e = 0.14;
                return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
            }

            void main() {
                vec3 hdr = texture2D(colortex0, texcoord).rgb;
                vec3 bloom = texture2D(colortex1, texcoord).rgb;
                vec3 color = (hdr + bloom * BLOOM_STRENGTH) * EXPOSURE;

                #ifdef ACES_TONEMAP
                color = acesFilmic(color);
                #else
                color = clamp(color, 0.0, 1.0);
                #endif

                // Gamma encode to sRGB
                color = pow(max(color, vec3(0.0)), vec3(1.0 / 2.2));

                // Subtle saturation / vibrance lift
                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(color.r, max(color.g, color.b));
                float minC = min(color.r, min(color.g, color.b));
                float sat = maxC - minC;
                color = mix(vec3(luma), color, 1.0 + VIBRANCE * (1.0 - sat));

                #ifdef VIGNETTE
                vec2 centered = texcoord * 2.0 - 1.0;
                float vig = 1.0 - dot(centered, centered) * 0.12;
                color *= clamp(vig, 0.78, 1.0);
                #endif

                // Fine 8-bit dither from noisetex to eliminate sky gradient banding
                vec2 noiseUv = texcoord * vec2(viewWidth / 256.0, viewHeight / 256.0);
                float dither = (texture2D(noisetex, noiseUv).r - 0.5) / 255.0;
                color = clamp(color + vec3(dither), 0.0, 1.0);

                gl_FragColor = vec4(color, 1.0);
            }
            """);

        return ShaderPack.fromInMemoryFiles(ENHANCED_ID, null, files);
    }
}
