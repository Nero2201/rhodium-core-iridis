package dev.iridis.shaderpack.pack;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Clean-room Apache-2.0 built-in Iris/OptiFine shaderpack bundled with Iridis so users can test
 * native Apple Silicon Metal shader execution ({@code GLSL → SPIR-V → MSL 3.1}) immediately out of
 * the box without downloading external packs first.
 */
public final class BuiltInShaderPacks {
    public static final String ENHANCED_ID = "(internal) Iridis Enhanced";

    private BuiltInShaderPacks() {}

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
