package dev.iridis.shaderpack.runtime;

import dev.iridis.shaderpack.compiler.Std140Layout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;

/**
 * Complete Iris/OptiFine per-frame uniform state with deterministic {@code std140} packing into
 * a {@link ByteBuffer} suitable for direct zero-copy upload to an Apple Silicon UMA {@code MTLBuffer}.
 */
public final class FrameUniforms {
    public final Matrix4f modelView = new Matrix4f();
    public final Matrix4f modelViewInverse = new Matrix4f();
    public final Matrix4f previousModelView = new Matrix4f();
    public final Matrix4f bobMatrix = new Matrix4f();
    public final Matrix4f projection = new Matrix4f();
    public final Matrix4f projectionInverse = new Matrix4f();
    public final Matrix4f previousProjection = new Matrix4f();
    public final Matrix4f modelViewProjection = new Matrix4f();
    public final Matrix3f normalMatrix = new Matrix3f();

    public final Matrix4f shadowModelView = new Matrix4f();
    public final Matrix4f shadowModelViewInverse = new Matrix4f();
    public final Matrix4f shadowProjection = new Matrix4f();
    public final Matrix4f shadowProjectionInverse = new Matrix4f();
    public final Matrix4f shadowModelViewProjection = new Matrix4f();
    public final Matrix3f shadowNormalMatrix = new Matrix3f();
    public final Matrix4f[] textureMatrix = new Matrix4f[] {
        new Matrix4f(),
        // Exact OptiFine/Iris lightmap matrix mapping gl_MultiTexCoord1 [0..240] -> [0.03125..0.96875].
        new Matrix4f().translation(8.0f / 256.0f, 8.0f / 256.0f, 0.0f).scale(1.0f / 256.0f, 1.0f / 256.0f, 1.0f),
        new Matrix4f(),
        new Matrix4f()
    };

    public final Vector3f cameraPosition = new Vector3f();
    public final Vector3i cameraPositionInt = new Vector3i();
    public final Vector3f cameraPositionFract = new Vector3f();
    public final Vector3f previousCameraPosition = new Vector3f();
    public final Vector3i previousCameraPositionInt = new Vector3i();
    public final Vector3f previousCameraPositionFract = new Vector3f();

    public final Vector3f sunPosition = new Vector3f(0f, 100f, 0f);
    public final Vector3f moonPosition = new Vector3f(0f, -100f, 0f);
    public final Vector3f shadowLightPosition = new Vector3f(0f, 100f, 0f);
    public final Vector3f upPosition = new Vector3f(0f, 100f, 0f);
    public final Vector3f fogColor = new Vector3f(0.75f, 0.85f, 1.0f);
    public final Vector3f skyColor = new Vector3f(0.45f, 0.68f, 1.0f);
    public final Vector3f playerLookVector = new Vector3f(0.0f, 0.0f, -1.0f);
    public final Vector4f fogParams = new Vector4f(0.0f, 192.0f, 0.005f, 1.0f / 192.0f);

    public int viewWidth = 1920;
    public int viewHeight = 1080;
    public float aspectRatio = 1920.0f / 1080.0f;
    public float near = 0.05f;
    public float far = 256.0f;

    public int worldTime = 6000;
    public int worldDay = 0;
    public int moonPhase = 0;
    public float sunAngle = 0.25f;
    public float shadowAngle = 0.25f;

    public float frameTimeCounter = 0.0f;
    public float frameTime = 1.0f / 120.0f; // Non-zero initial frameTime avoids TAA NaN on first frame
    public int frameCounter = 0;

    public float rainStrength = 0.0f;
    public float wetness = 0.0f;
    public float thunderStrength = 0.0f;
    public float frameTimeSmooth = 1.0f / 60.0f;
    public float rainFactorSmooth = 0.0f;
    public float eyeBrightnessSmooth01 = 1.0f;
    public float eyeBrightnessSkyOpen = 1.0f;
    public float isEyeInCaveSmooth = 0.0f;
    public float eyeAltitude = 64.0f;
    public int eyeBrightnessX = 240;
    public int eyeBrightnessY = 240;
    public float eyeBrightnessSmoothX = 240.0f;
    public float eyeBrightnessSmoothY = 240.0f;
    public int isEyeInWater = 0;
    public float nightVision = 0.0f;
    public float blindness = 0.0f;
    public float darknessFactor = 0.0f;
    public float darknessLightFactor = 0.0f;
    public float cloudHeight = 192.0f;
    public float centerDepthSmooth = 0.5f;
    public float screenBrightness = 0.5f;
    public int hideGUI = 0;
    public int firstPersonCamera = 1;
    public int fogMode = 9729; // GL_LINEAR
    public int renderStage = 0;
    public int heldItemId = 0;
    public int heldBlockLightValue = 0;
    public int heldItemId2 = 0;
    public int heldBlockLightValue2 = 0;
    public int entityId = -1;
    public int blockEntityId = -1;
    public int currentRenderedItemId = 0;
    public final Vector4f entityColor = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);
    public float alphaTestRef = 0.004f;
    public int atlasWidth = 2048;
    public int atlasHeight = 2048;

    // Live biome & player state consumed by OptiFine/Iris shaders.properties custom uniforms
    public int biomeId = 1; // BIOME_PLAINS
    public int biomeCategory = 1;
    public int biomePrecipitation = 1; // 0=NONE, 1=RAIN, 2=SNOW
    public float biomeTemperature = 0.8f;
    public float biomeRainfall = 0.4f;
    public float playerHealth = 20.0f;
    public float playerMaxHealth = 20.0f;
    public float playerMood = 0.0f;
    public boolean playerHurt = false;
    public boolean playerSneaking = false;
    public boolean playerSprinting = false;
    public boolean playerOnGround = true;
    public boolean playerBurning = false;
    public boolean playerInvisible = false;

    private final Map<String, float[]> customUniforms = new HashMap<>();

    public void setCustomUniform(String name, float[] values) {
        if (name != null && values != null) {
            customUniforms.put(name, values);
        }
    }

    public float[] customUniform(String name) {
        return customUniforms.get(name);
    }

    public void clearCustomUniforms() {
        customUniforms.clear();
    }

    private static final Vector3f ZERO_VEC3 = new Vector3f(0.0f, 0.0f, 0.0f);

    private long lastFrameNs = 0L;
    public final Matrix4f unjitteredProjection = new Matrix4f();
    public final Matrix4f unjitteredProjectionInverse = new Matrix4f();
    public final Matrix4f previousUnjitteredProjection = new Matrix4f();
    public float jitterOffsetX = 0.0f;
    public float jitterOffsetY = 0.0f;
    private final Vector4f tmpVec4 = new Vector4f();
    private final Matrix4f tmpMvInv = new Matrix4f();
    private final Matrix4f tmpProjInv = new Matrix4f();
    private final Matrix4f tmpMvp = new Matrix4f();
    private final Matrix3f tmpNorm = new Matrix3f();
    private final Matrix4f tmpWorldCelestial = new Matrix4f();
    private final Matrix4f tmpViewCelestial = new Matrix4f();
    private final Matrix4f tmpInvWorldCelestial = new Matrix4f();
    private final Matrix4f tmpShadowRot = new Matrix4f();

    public void beginFrame(int width, int height) {
        previousModelView.set(modelView);
        if (unjitteredProjection.m00() != 0.0f || unjitteredProjection.m11() != 0.0f) {
            previousProjection.set(unjitteredProjection);
            previousUnjitteredProjection.set(unjitteredProjection);
        } else {
            previousProjection.set(projection);
            previousUnjitteredProjection.set(projection);
        }
        jitterOffsetX = 0.0f;
        jitterOffsetY = 0.0f;
        previousCameraPosition.set(cameraPosition);
        previousCameraPositionInt.set(cameraPositionInt);
        previousCameraPositionFract.set(cameraPositionFract);

        this.viewWidth = Math.max(1, width);
        this.viewHeight = Math.max(1, height);
        this.aspectRatio = (float) this.viewWidth / (float) this.viewHeight;

        long now = System.nanoTime();
        if (lastFrameNs != 0L) {
            float dt = (float) ((now - lastFrameNs) / 1e9);
            this.frameTime = Math.clamp(dt, 1.0f / 1000.0f, 0.25f);
        } else {
            this.frameTime = 1.0f / 60.0f;
        }
        lastFrameNs = now;
        frameTimeCounter = (frameTimeCounter + frameTime) % 3600.0f;
        frameCounter++;
    }

    public void setCameraPosition(double x, double y, double z) {
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        int iz = (int) Math.floor(z);
        cameraPositionInt.set(ix, iy, iz);
        cameraPositionFract.set((float) (x - ix), (float) (y - iy), (float) (z - iz));
        cameraPosition.set((float) x, (float) y, (float) z);
        eyeAltitude = (float) y;
    }

    /** Updates exponential-decay smoothed uniforms (wetness, eyeBrightnessSmooth) matching OptiFine/Iris. */
    public void updateSmoothedValues() {
        float wetHalfLife = rainStrength > wetness ? 600.0f : 200.0f;
        float wetAlpha = 1.0f - (float) Math.pow(0.5, frameTime / wetHalfLife);
        wetness += (rainStrength - wetness) * wetAlpha;

        float eyeAlpha = 1.0f - (float) Math.pow(0.5, frameTime / 10.0f);
        eyeBrightnessSmoothX += (eyeBrightnessX - eyeBrightnessSmoothX) * eyeAlpha;
        eyeBrightnessSmoothY += (eyeBrightnessY - eyeBrightnessSmoothY) * eyeAlpha;

        float fastAlpha = 1.0f - (float) Math.pow(0.5, frameTime / 0.25f);
        frameTimeSmooth += (frameTime - frameTimeSmooth) * fastAlpha;
        float rainAlpha = 1.0f - (float) Math.pow(0.5, frameTime / 3.0f);
        rainFactorSmooth += (rainStrength - rainFactorSmooth) * rainAlpha;
        float skyNorm = Math.clamp(eyeBrightnessY / 240.0f, 0.0f, 1.0f);
        eyeBrightnessSmooth01 += (skyNorm - eyeBrightnessSmooth01) * fastAlpha;
        float skyOpen = eyeBrightnessY > 239 ? 1.0f : 0.0f;
        eyeBrightnessSkyOpen += (skyOpen - eyeBrightnessSkyOpen) * fastAlpha;
        float caveTarget = (isEyeInWater == 0 && eyeAltitude < 5.0f) ? (1.0f - skyNorm) : 0.0f;
        isEyeInCaveSmooth += (caveTarget - isEyeInCaveSmooth) * fastAlpha;
    }

    /**
     * Computes OptiFine/Iris view-space celestial vectors ({@code sunPosition}, {@code moonPosition},
     * {@code shadowLightPosition}, {@code upPosition}) and shadow camera matrices from {@code skyAngle}
     * (in [0, 1) where 0 = noon, 0.25 = sunset, 0.5 = midnight, 0.75 = sunrise) and {@code sunPathRotation}.
     */
    public void updateCelestialVectorsAndShadowMatrices(float skyAngle01, float sunPathRotationDeg, float shadowDist) {
        updateCelestialVectorsAndShadowMatrices(skyAngle01, sunPathRotationDeg, shadowDist, 2.0f);
    }

    /**
     * Computes OptiFine/Iris view-space celestial vectors ({@code sunPosition}, {@code moonPosition},
     * {@code shadowLightPosition}, {@code upPosition}) and texel-snapped shadow camera matrices from
     * {@code skyAngle01}, {@code sunPathRotationDeg}, {@code shadowDist}, and {@code shadowIntervalSize}.
     */
    public void updateCelestialVectorsAndShadowMatrices(
        float skyAngle01, float sunPathRotationDeg, float shadowDist, float shadowIntervalSize
    ) {
        // OptiFine convention: sunAngle in [0, 1) where 0 = sunrise, 0.25 = noon, 0.5 = sunset, 0.75 = midnight
        float optiSun = skyAngle01 < 0.75f ? (skyAngle01 + 0.25f) : (skyAngle01 - 0.75f);
        this.sunAngle = optiSun;
        this.shadowAngle = optiSun < 0.5f ? optiSun : (optiSun - 0.5f);

        // World-space celestial rotation matching Minecraft's SkyRenderer:
        // rotateY(-90), rotateZ(sunPathRotation), rotateX(skyAngle * 360)
        tmpWorldCelestial.identity()
            .rotateY((float) Math.toRadians(-90.0))
            .rotateZ((float) Math.toRadians(sunPathRotationDeg))
            .rotateX((float) (skyAngle01 * Math.PI * 2.0));

        tmpViewCelestial.set(modelView).mul(tmpWorldCelestial);
        tmpVec4.set(0.0f, 100.0f, 0.0f, 0.0f).mul(tmpViewCelestial);
        sunPosition.set(tmpVec4.x, tmpVec4.y, tmpVec4.z);
        moonPosition.set(-tmpVec4.x, -tmpVec4.y, -tmpVec4.z);
        if (optiSun < 0.5f) {
            shadowLightPosition.set(sunPosition);
        } else {
            shadowLightPosition.set(moonPosition);
        }

        tmpVec4.set(0.0f, 100.0f, 0.0f, 0.0f).mul(modelView);
        upPosition.set(tmpVec4.x, tmpVec4.y, tmpVec4.z);

        // Exact OptiFine/Iris OpenGL [-1, +1] orthographic shadow projection (near=0.05, far=256.0, span=255.95).
        // Paired with shadowModelView translate(0, 0, -100), camera sits at z_eye=-100 (100m toward sun, 156m away),
        // giving 2x shadow depth precision and exact world-space leaf/block shadow bias in packs like Complementary!
        float halfExtent = Math.max(16.0f, shadowDist);
        shadowProjection.identity().ortho(-halfExtent, halfExtent, -halfExtent, halfExtent, 0.05f, 256.0f, false);

        // Exact shadowModelView aligned to worldCelestial so +Z_shadow points directly toward the
        // active light (sun by day, moon by night), with OptiFine/Iris shadowIntervalSize texel snapping
        // so leaf & block shadow edges stay rock-steady during camera movement.
        tmpWorldCelestial.invert(tmpInvWorldCelestial);
        tmpShadowRot.identity();
        if (optiSun >= 0.5f) {
            tmpShadowRot.rotateY((float) Math.PI);
        }
        tmpShadowRot.rotateX((float) (Math.PI * 0.5)).mul(tmpInvWorldCelestial);

        float snapX = 0.0f, snapY = 0.0f, snapZ = 0.0f;
        if (shadowIntervalSize > 1e-4f) {
            tmpVec4.set(cameraPosition.x, cameraPosition.y, cameraPosition.z, 0.0f).mul(tmpShadowRot);
            snapX = tmpVec4.x - (float) Math.floor(tmpVec4.x / shadowIntervalSize) * shadowIntervalSize;
            snapY = tmpVec4.y - (float) Math.floor(tmpVec4.y / shadowIntervalSize) * shadowIntervalSize;
            snapZ = tmpVec4.z - (float) Math.floor(tmpVec4.z / shadowIntervalSize) * shadowIntervalSize;
        }
        shadowModelView.identity().translate(snapX, snapY, -100.0f + snapZ).mul(tmpShadowRot);
    }

    /**
     * Applies a subpixel projection jitter ({@code jxPixels, jyPixels} in [-0.5, +0.5) input texels)
     * for hardware Apple Silicon {@code MTLFXTemporalScaler} anti-aliasing while preserving the exact
     * unjittered projection for motion vector reprojection.
     */
    public void applyTemporalSubpixelJitter(float jxPixels, float jyPixels, int workW, int workH) {
        unjitteredProjection.set(projection);
        unjitteredProjection.invert(unjitteredProjectionInverse);
        if (Math.abs(jxPixels) > 1e-6f || Math.abs(jyPixels) > 1e-6f) {
            float ndcX = (2.0f * jxPixels) / Math.max(1, workW);
            float ndcY = (2.0f * jyPixels) / Math.max(1, workH);
            // OpenGL right-handed clip space has clip.w = -view.z, so subtracting ndc from m20/m21 shifts clip.xy/w by +ndc.
            projection.m20(projection.m20() - ndcX);
            projection.m21(projection.m21() - ndcY);
            this.jitterOffsetX = -jxPixels;
            this.jitterOffsetY = -jyPixels;
        } else {
            this.jitterOffsetX = 0.0f;
            this.jitterOffsetY = 0.0f;
        }
    }

    public void clearTemporalSubpixelJitter() {
        unjitteredProjection.set(projection);
        unjitteredProjection.invert(unjitteredProjectionInverse);
        this.jitterOffsetX = 0.0f;
        this.jitterOffsetY = 0.0f;
    }

    public static float halton(int index, int base) {
        float f = 1.0f;
        float r = 0.0f;
        int i = index;
        while (i > 0) {
            f /= (float) base;
            r += f * (i % base);
            i /= base;
        }
        return r;
    }

    public void recomputeDerivedMatrices() {
        modelView.invert(modelViewInverse);
        projection.invert(projectionInverse);
        projection.mul(modelView, modelViewProjection);
        modelView.normal(normalMatrix);
        shadowModelView.invert(shadowModelViewInverse);
        shadowProjection.invert(shadowProjectionInverse);
        shadowProjection.mul(shadowModelView, shadowModelViewProjection);
        shadowModelView.normal(shadowNormalMatrix);
    }

    /**
     * Packs every uniform declared in {@code layout} into {@code out} starting at position 0.
     * Unrecognized uniforms stay zero-initialized (matching OpenGL default behavior).
     */
    public void packInto(Std140Layout layout, ByteBuffer out) {
        packInto(layout, out, false);
    }

    /**
     * Packs every uniform declared in {@code layout} into {@code out}. When {@code shadowPass} is
     * {@code true}, legacy/core {@code gl_ModelViewMatrix} / {@code gl_ProjectionMatrix} /
     * {@code gl_NormalMatrix} bind the shadow camera matrices per the OptiFine/Iris specification.
     */
    public void packInto(Std140Layout layout, ByteBuffer out, boolean shadowPass) {
        packInto(layout, out, shadowPass, null, null, null);
    }

    /**
     * Packs every uniform declared in {@code layout} into {@code out}, optionally overriding per-draw
     * {@code gl_ModelViewMatrix}/{@code gl_ProjectionMatrix}/{@code gl_TextureMatrix[0]} while keeping
     * {@code gbufferModelView}/{@code gbufferProjection} pinned to the world camera (Iris/OptiFine spec).
     */
    public void packInto(
        Std140Layout layout,
        ByteBuffer out,
        boolean shadowPass,
        Matrix4f overrideModelView,
        Matrix4f overrideProjection,
        Matrix4f overrideTexMat0
    ) {
        ByteBuffer buf = out.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int size = layout.totalBytes();
        if (buf.isDirect() && size > 0) {
            MemoryUtil.memSet(MemoryUtil.memAddress(buf), 0, size);
        } else {
            for (int i = 0; i < size; i += 4) {
                buf.putInt(i, 0);
            }
        }

        Matrix4f activeMv;
        Matrix4f activeMvInv;
        Matrix3f activeNorm;
        if (overrideModelView != null) {
            activeMv = overrideModelView;
            overrideModelView.invert(tmpMvInv);
            activeMvInv = tmpMvInv;
            overrideModelView.normal(tmpNorm);
            activeNorm = tmpNorm;
        } else {
            activeMv = shadowPass ? shadowModelView : modelView;
            activeMvInv = shadowPass ? shadowModelViewInverse : modelViewInverse;
            activeNorm = shadowPass ? shadowNormalMatrix : normalMatrix;
        }

        Matrix4f activeProj;
        Matrix4f activeProjInv;
        if (overrideProjection != null) {
            activeProj = overrideProjection;
            overrideProjection.invert(tmpProjInv);
            activeProjInv = tmpProjInv;
        } else {
            activeProj = shadowPass ? shadowProjection : projection;
            activeProjInv = shadowPass ? shadowProjectionInverse : projectionInverse;
        }

        Matrix4f activeMvp;
        if (overrideModelView != null || overrideProjection != null) {
            activeProj.mul(activeMv, tmpMvp);
            activeMvp = tmpMvp;
        } else {
            activeMvp = shadowPass ? shadowModelViewProjection : modelViewProjection;
        }

        boolean hasCustom = !customUniforms.isEmpty();
        for (var field : layout.fields().values()) {
            int off = field.byteOffset();
            if (hasCustom) {
                float[] custom = customUniforms.get(field.name());
                if (custom != null) {
                    putCustomValue(buf, off, field.glslType(), custom);
                    continue;
                }
            }
            switch (field.name()) {
                case "gbufferModelView" -> putMat4(buf, off, modelView);
                case "gl_ModelViewMatrix", "iridis_ModelViewMatrix", "modelViewMatrix" -> putMat4(buf, off, activeMv);
                case "gbufferModelViewInverse" -> putMat4(buf, off, modelViewInverse);
                case "gl_ModelViewMatrixInverse", "iridis_ModelViewMatrixInverse", "modelViewMatrixInverse" -> putMat4(buf, off, activeMvInv);
                case "gbufferPreviousModelView" -> putMat4(buf, off, previousModelView);
                case "gbufferProjection" -> putMat4(buf, off, projection);
                case "gl_ProjectionMatrix", "iridis_ProjectionMatrix", "projectionMatrix" -> putMat4(buf, off, activeProj);
                case "gbufferProjectionInverse" -> putMat4(buf, off, projectionInverse);
                case "gl_ProjectionMatrixInverse", "iridis_ProjectionMatrixInverse", "projectionMatrixInverse" -> putMat4(buf, off, activeProjInv);
                case "gbufferPreviousProjection" -> putMat4(buf, off, previousProjection);
                case "gl_ModelViewProjectionMatrix", "iridis_ModelViewProjectionMatrix" -> putMat4(buf, off, activeMvp);
                case "gl_NormalMatrix", "iridis_NormalMatrix", "normalMatrix" -> putMat3(buf, off, activeNorm);
                case "iridis_CameraBlockPos" -> putIVec3(buf, off, cameraPositionInt);
                case "iridis_CameraOffset" -> {
                    buf.putFloat(off, -cameraPositionFract.x);
                    buf.putFloat(off + 4, -cameraPositionFract.y);
                    buf.putFloat(off + 8, -cameraPositionFract.z);
                }
                case "gl_TextureMatrix", "iridis_TextureMatrix" -> {
                    int count = Math.min(field.arrayLength(), textureMatrix.length);
                    for (int i = 0; i < count; i++) {
                        Matrix4f tm = (i == 0 && overrideTexMat0 != null) ? overrideTexMat0 : textureMatrix[i];
                        putMat4(buf, off + i * 64, tm);
                    }
                }
                case "shadowModelView" -> putMat4(buf, off, shadowModelView);
                case "shadowModelViewInverse" -> putMat4(buf, off, shadowModelViewInverse);
                case "shadowProjection" -> putMat4(buf, off, shadowProjection);
                case "shadowProjectionInverse" -> putMat4(buf, off, shadowProjectionInverse);

                case "cameraPosition" -> putVec3(buf, off, cameraPosition);
                case "eyePosition" -> putVec3(buf, off, cameraPosition);
                case "relativeEyePosition" -> putVec3(buf, off, ZERO_VEC3);
                case "playerLookVector" -> putVec3(buf, off, playerLookVector);
                case "cameraPositionInt" -> putIVec3(buf, off, cameraPositionInt);
                case "cameraPositionFract" -> putVec3(buf, off, cameraPositionFract);
                case "previousCameraPosition" -> putVec3(buf, off, previousCameraPosition);
                case "previousCameraPositionInt" -> putIVec3(buf, off, previousCameraPositionInt);
                case "previousCameraPositionFract" -> putVec3(buf, off, previousCameraPositionFract);
                case "sunPosition" -> putVec3(buf, off, sunPosition);
                case "moonPosition" -> putVec3(buf, off, moonPosition);
                case "shadowLightPosition" -> putVec3(buf, off, shadowLightPosition);
                case "upPosition" -> putVec3(buf, off, upPosition);
                case "fogColor" -> putVec3(buf, off, fogColor);
                case "iridis_FogColor" -> {
                    buf.putFloat(off, fogColor.x);
                    buf.putFloat(off + 4, fogColor.y);
                    buf.putFloat(off + 8, fogColor.z);
                    buf.putFloat(off + 12, 1.0f);
                }
                case "iridis_FogParams" -> {
                    buf.putFloat(off, fogParams.x);
                    buf.putFloat(off + 4, fogParams.y);
                    buf.putFloat(off + 8, fogParams.z);
                    buf.putFloat(off + 12, fogParams.w);
                }
                case "skyColor" -> putVec3(buf, off, skyColor);

                case "viewWidth" -> putScalar(buf, off, field.glslType(), viewWidth);
                case "viewHeight" -> putScalar(buf, off, field.glslType(), viewHeight);
                case "aspectRatio" -> putScalar(buf, off, field.glslType(), aspectRatio);
                case "near" -> putScalar(buf, off, field.glslType(), near);
                case "far", "farPlane" -> putScalar(buf, off, field.glslType(), far);
                case "currentPlayerHealth" -> putScalar(buf, off, field.glslType(), playerMaxHealth > 0.0f ? (playerHealth / playerMaxHealth) : 1.0f);
                case "maxPlayerHealth" -> putScalar(buf, off, field.glslType(), playerMaxHealth > 0.0f ? playerMaxHealth : 20.0f);
                case "playerMood" -> putScalar(buf, off, field.glslType(), playerMood);
                case "is_alive" -> putIntScalar(buf, off, field.glslType(), playerHealth > 0.0f ? 1 : 0);
                case "is_hurt" -> putIntScalar(buf, off, field.glslType(), playerHurt ? 1 : 0);
                case "is_sneaking" -> putIntScalar(buf, off, field.glslType(), playerSneaking ? 1 : 0);
                case "is_sprinting" -> putIntScalar(buf, off, field.glslType(), playerSprinting ? 1 : 0);
                case "is_on_ground" -> putIntScalar(buf, off, field.glslType(), playerOnGround ? 1 : 0);
                case "is_burning" -> putIntScalar(buf, off, field.glslType(), playerBurning ? 1 : 0);
                case "is_invisible" -> putIntScalar(buf, off, field.glslType(), playerInvisible ? 1 : 0);
                case "isDead" -> putIntScalar(buf, off, field.glslType(), playerHealth <= 0.0f ? 1 : 0);
                case "worldTime" -> putIntScalar(buf, off, field.glslType(), worldTime);
                case "worldDay" -> putIntScalar(buf, off, field.glslType(), worldDay);
                case "moonPhase" -> putIntScalar(buf, off, field.glslType(), moonPhase);
                case "sunAngle" -> putScalar(buf, off, field.glslType(), sunAngle);
                case "shadowAngle" -> putScalar(buf, off, field.glslType(), shadowAngle);
                case "frameTimeCounter" -> putScalar(buf, off, field.glslType(), frameTimeCounter);
                case "frameTime" -> putScalar(buf, off, field.glslType(), frameTime);
                case "frameCounter" -> putIntScalar(buf, off, field.glslType(), frameCounter);
                case "rainStrength" -> putScalar(buf, off, field.glslType(), rainStrength);
                case "wetness" -> putScalar(buf, off, field.glslType(), wetness);
                case "thunderStrength" -> putScalar(buf, off, field.glslType(), thunderStrength);
                case "eyeAltitude" -> putScalar(buf, off, field.glslType(), eyeAltitude);
                case "eyeBrightness" -> {
                    buf.putInt(off, eyeBrightnessX);
                    buf.putInt(off + 4, eyeBrightnessY);
                }
                case "eyeBrightnessSmooth" -> {
                    buf.putInt(off, Math.round(eyeBrightnessSmoothX));
                    buf.putInt(off + 4, Math.round(eyeBrightnessSmoothY));
                }
                case "isEyeInWater" -> putIntScalar(buf, off, field.glslType(), isEyeInWater);
                case "nightVision" -> putScalar(buf, off, field.glslType(), nightVision);
                case "blindness" -> putScalar(buf, off, field.glslType(), blindness);
                case "darknessFactor" -> putScalar(buf, off, field.glslType(), darknessFactor);
                case "darknessLightFactor" -> putScalar(buf, off, field.glslType(), darknessLightFactor);
                case "maxBlindnessDarkness" -> putScalar(buf, off, field.glslType(), Math.max(blindness, darknessFactor));
                case "cloudHeight" -> putScalar(buf, off, field.glslType(), cloudHeight);
                case "centerDepthSmooth" -> putScalar(buf, off, field.glslType(), centerDepthSmooth);
                case "screenBrightness" -> putScalar(buf, off, field.glslType(), screenBrightness);
                case "hideGUI" -> putIntScalar(buf, off, field.glslType(), hideGUI);
                case "firstPersonCamera" -> putIntScalar(buf, off, field.glslType(), firstPersonCamera);
                case "fogMode" -> putIntScalar(buf, off, field.glslType(), fogMode);
                case "renderStage" -> putIntScalar(buf, off, field.glslType(), renderStage);
                case "atlasSize" -> {
                    buf.putInt(off, atlasWidth);
                    buf.putInt(off + 4, atlasHeight);
                }
                case "heldItemId" -> putIntScalar(buf, off, field.glslType(), heldItemId);
                case "heldBlockLightValue" -> putIntScalar(buf, off, field.glslType(), heldBlockLightValue);
                case "heldItemId2" -> putIntScalar(buf, off, field.glslType(), heldItemId2);
                case "heldBlockLightValue2" -> putIntScalar(buf, off, field.glslType(), heldBlockLightValue2);
                case "entityId" -> putIntScalar(buf, off, field.glslType(), entityId);
                case "blockEntityId" -> putIntScalar(buf, off, field.glslType(), blockEntityId);
                case "currentRenderedItemId" -> putIntScalar(buf, off, field.glslType(), currentRenderedItemId);
                case "entityColor" -> {
                    buf.putFloat(off, entityColor.x);
                    buf.putFloat(off + 4, entityColor.y);
                    buf.putFloat(off + 8, entityColor.z);
                    buf.putFloat(off + 12, entityColor.w);
                }
                case "alphaTestRef" -> putScalar(buf, off, field.glslType(), alphaTestRef);
                case "fogStart" -> putScalar(buf, off, field.glslType(), fogParams.x);
                case "fogEnd" -> putScalar(buf, off, field.glslType(), fogParams.y);
                case "fogDensity" -> putScalar(buf, off, field.glslType(), fogParams.z);
                // Common Iris/OptiFine custom uniforms (used by Complementary, BSL, Bliss, etc.)
                case "framemod2" -> putScalar(buf, off, field.glslType(), Math.floorMod(frameCounter, 2));
                case "framemod4" -> putScalar(buf, off, field.glslType(), Math.floorMod(frameCounter, 4));
                case "framemod8" -> putScalar(buf, off, field.glslType(), Math.floorMod(frameCounter, 8));
                case "framemod600" -> putScalar(buf, off, field.glslType(), Math.floorMod(frameCounter, 600));
                case "frameTimeSmooth" -> putScalar(buf, off, field.glslType(), frameTimeSmooth);
                case "rainFactor" -> putScalar(buf, off, field.glslType(), rainFactorSmooth);
                case "eyeBrightnessM" -> putScalar(buf, off, field.glslType(), eyeBrightnessSmooth01);
                case "eyeBrightnessM2" -> putScalar(buf, off, field.glslType(), eyeBrightnessSkyOpen);
                case "isEyeInCave" -> putScalar(buf, off, field.glslType(), isEyeInCaveSmooth);
                case "inRainy" -> putScalar(buf, off, field.glslType(), 1.0f);
                case "inDry", "inSnowy", "starter", "inSulfurCaves", "inIceCaves" -> putScalar(buf, off, field.glslType(), 0.0f);
                default -> {}
            }
        }
    }

    private static void putCustomValue(ByteBuffer buf, int off, String type, float[] vals) {
        int n = vals.length;
        float v0 = n > 0 ? vals[0] : 0f;
        float v1 = n > 1 ? vals[1] : 0f;
        float v2 = n > 2 ? vals[2] : 0f;
        float v3 = n > 3 ? vals[3] : 0f;
        switch (type) {
            case "int", "uint" -> buf.putInt(off, Math.round(v0));
            case "bool" -> buf.putInt(off, v0 != 0.0f ? 1 : 0);
            case "vec2" -> { buf.putFloat(off, v0); buf.putFloat(off + 4, v1); }
            case "ivec2", "uvec2", "bvec2" -> { buf.putInt(off, Math.round(v0)); buf.putInt(off + 4, Math.round(v1)); }
            case "vec3" -> { buf.putFloat(off, v0); buf.putFloat(off + 4, v1); buf.putFloat(off + 8, v2); }
            case "ivec3", "uvec3", "bvec3" -> { buf.putInt(off, Math.round(v0)); buf.putInt(off + 4, Math.round(v1)); buf.putInt(off + 8, Math.round(v2)); }
            case "vec4" -> { buf.putFloat(off, v0); buf.putFloat(off + 4, v1); buf.putFloat(off + 8, v2); buf.putFloat(off + 12, v3); }
            case "ivec4", "uvec4", "bvec4" -> { buf.putInt(off, Math.round(v0)); buf.putInt(off + 4, Math.round(v1)); buf.putInt(off + 8, Math.round(v2)); buf.putInt(off + 12, Math.round(v3)); }
            default -> buf.putFloat(off, v0);
        }
    }

    private static void putScalar(ByteBuffer buf, int off, String type, float v) {
        if ("int".equals(type) || "uint".equals(type)) buf.putInt(off, Math.round(v));
        else buf.putFloat(off, v);
    }

    private static void putIntScalar(ByteBuffer buf, int off, String type, int v) {
        if ("float".equals(type)) buf.putFloat(off, (float) v);
        else buf.putInt(off, v);
    }

    private static void putVec3(ByteBuffer buf, int off, Vector3f v) {
        buf.putFloat(off, v.x);
        buf.putFloat(off + 4, v.y);
        buf.putFloat(off + 8, v.z);
    }

    private static void putIVec3(ByteBuffer buf, int off, Vector3i v) {
        buf.putInt(off, v.x);
        buf.putInt(off + 4, v.y);
        buf.putInt(off + 8, v.z);
    }

    private static void putMat4(ByteBuffer buf, int off, Matrix4f m) {
        m.get(off, buf);
    }

    private static void putMat3(ByteBuffer buf, int off, Matrix3f m) {
        // std140 mat3 is 3 columns padded to vec4 (16 bytes per column)
        buf.putFloat(off + 0, m.m00);
        buf.putFloat(off + 4, m.m01);
        buf.putFloat(off + 8, m.m02);
        buf.putFloat(off + 16, m.m10);
        buf.putFloat(off + 20, m.m11);
        buf.putFloat(off + 24, m.m12);
        buf.putFloat(off + 32, m.m20);
        buf.putFloat(off + 36, m.m21);
        buf.putFloat(off + 40, m.m22);
    }
}
