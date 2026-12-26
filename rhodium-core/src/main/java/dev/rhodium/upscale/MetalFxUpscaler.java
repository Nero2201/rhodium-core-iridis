package dev.rhodium.upscale;

import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;

/**
 * Managed wrapper around native {@code MTLFXSpatialScaler} and {@code MTLFXTemporalScaler}.
 * Recreates the underlying scaler lazily whenever dimensions or pixel formats change.
 */
public final class MetalFxUpscaler implements AutoCloseable {
    private final long ctx;
    private long spatialHandle;
    private int spInW, spInH, spOutW, spOutH, spInFmt, spOutFmt, spMode;

    private long temporalHandle;
    private int tpInW, tpInH, tpOutW, tpOutH, tpColorFmt, tpDepthFmt, tpMotionFmt, tpReactiveFmt, tpOutFmt;

    private long frameGenHandle;
    private int fgInW, fgInH, fgOutW, fgOutH, fgColorFmt, fgDepthFmt, fgMotionFmt, fgOutFmt, fgUiFmt;

    public MetalFxUpscaler(long ctx) {
        this.ctx = ctx;
    }

    public boolean upscaleSpatial(
        long frameHandle,
        long inTex, int inW, int inH, int inFmt,
        long outTex, int outW, int outH, int outFmt,
        int colorMode
    ) {
        if (spatialHandle == 0L
            || spInW != inW || spInH != inH || spOutW != outW || spOutH != outH
            || spInFmt != inFmt || spOutFmt != outFmt || spMode != colorMode) {
            releaseSpatial();
            spatialHandle = MetalNative.mfxSpatialCreate(ctx, inW, inH, outW, outH, inFmt, outFmt, colorMode);
            spInW = inW;
            spInH = inH;
            spOutW = outW;
            spOutH = outH;
            spInFmt = inFmt;
            spOutFmt = outFmt;
            spMode = colorMode;
        }
        if (spatialHandle == 0L) {
            return false;
        }
        return MetalNative.mfxSpatialEncode(frameHandle, spatialHandle, inTex, outTex);
    }

    public boolean upscaleSpatialPerceptual(
        long frameHandle,
        long inTex, int inW, int inH, int inFmt,
        long outTex, int outW, int outH, int outFmt
    ) {
        return upscaleSpatial(
            frameHandle, inTex, inW, inH, inFmt, outTex, outW, outH, outFmt, MetalConst.MFX_COLOR_PERCEPTUAL
        );
    }

    public boolean upscaleTemporal(
        long frameHandle,
        long colorTex, int inW, int inH, int colorFmt,
        long depthTex, int depthFmt,
        long motionTex, int motionFmt,
        long reactiveTex, int reactiveFmt,
        long outTex, int outW, int outH, int outFmt,
        float jitterX, float jitterY, boolean depthReversed, boolean reset
    ) {
        int effectiveReactiveFmt = reactiveTex != 0L ? reactiveFmt : MetalConst.FMT_INVALID;
        boolean recreated = false;
        if (temporalHandle == 0L
            || tpInW != inW || tpInH != inH || tpOutW != outW || tpOutH != outH
            || tpColorFmt != colorFmt || tpDepthFmt != depthFmt || tpMotionFmt != motionFmt
            || tpReactiveFmt != effectiveReactiveFmt || tpOutFmt != outFmt) {
            releaseTemporal();
            temporalHandle = MetalNative.mfxTemporalCreate(
                ctx, inW, inH, outW, outH, colorFmt, depthFmt, motionFmt, effectiveReactiveFmt, outFmt
            );
            tpInW = inW;
            tpInH = inH;
            tpOutW = outW;
            tpOutH = outH;
            tpColorFmt = colorFmt;
            tpDepthFmt = depthFmt;
            tpMotionFmt = motionFmt;
            tpReactiveFmt = effectiveReactiveFmt;
            tpOutFmt = outFmt;
            recreated = true;
        }
        if (temporalHandle == 0L) {
            return false;
        }
        return MetalNative.mfxTemporalEncode(
            frameHandle, temporalHandle, colorTex, depthTex, motionTex, reactiveTex, outTex,
            jitterX, jitterY, depthReversed, reset || recreated
        );
    }

    public boolean interpolateFrame(
        long frameHandle,
        long colorTex, long prevColorTex, int outW, int outH, int colorFmt,
        long depthTex, int inW, int inH, int depthFmt,
        long motionTex, int motionFmt,
        long outTex, int outFmt,
        long uiTex, int uiFmt, boolean uiComposited,
        float deltaTime, float nearPlane, float farPlane, float fovDeg, float aspectRatio,
        boolean depthReversed, boolean reset
    ) {
        int effUiFmt = uiTex != 0L ? uiFmt : MetalConst.FMT_INVALID;
        boolean recreated = false;
        if (frameGenHandle == 0L
            || fgInW != inW || fgInH != inH || fgOutW != outW || fgOutH != outH
            || fgColorFmt != colorFmt || fgDepthFmt != depthFmt || fgMotionFmt != motionFmt
            || fgOutFmt != outFmt || fgUiFmt != effUiFmt) {
            releaseFrameGen();
            frameGenHandle = MetalNative.mfxFrameGenCreate(
                ctx, inW, inH, outW, outH, colorFmt, depthFmt, motionFmt, outFmt, effUiFmt
            );
            fgInW = inW;
            fgInH = inH;
            fgOutW = outW;
            fgOutH = outH;
            fgColorFmt = colorFmt;
            fgDepthFmt = depthFmt;
            fgMotionFmt = motionFmt;
            fgOutFmt = outFmt;
            fgUiFmt = effUiFmt;
            recreated = true;
        }
        if (frameGenHandle == 0L) {
            return false;
        }
        return MetalNative.mfxFrameGenEncode(
            frameHandle, frameGenHandle, colorTex, prevColorTex, depthTex, motionTex, outTex,
            uiTex, uiComposited,
            deltaTime, nearPlane, farPlane, fovDeg, aspectRatio, depthReversed, reset || recreated
        );
    }

    private void releaseSpatial() {
        if (spatialHandle != 0L) {
            MetalNative.release(spatialHandle);
            spatialHandle = 0L;
        }
    }

    private void releaseTemporal() {
        if (temporalHandle != 0L) {
            MetalNative.release(temporalHandle);
            temporalHandle = 0L;
        }
    }

    private void releaseFrameGen() {
        if (frameGenHandle != 0L) {
            MetalNative.release(frameGenHandle);
            frameGenHandle = 0L;
        }
    }

    @Override
    public void close() {
        releaseSpatial();
        releaseTemporal();
        releaseFrameGen();
    }
}
