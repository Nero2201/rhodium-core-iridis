package dev.rhodium.upscale;

/**
 * Closed-loop dynamic resolution controller targeting Apple Silicon ProMotion frame budgets
 * (default 120 FPS / 8.33 ms on M4 Pro). Uses asymmetric hysteresis and cooldown windows to
 * preserve temporal shaderpack history (TAA / volumetric cloud reprojection).
 */
public final class RenderScaleController {
    public enum Mode {
        FIXED,
        AUTO_DYNAMIC
    }

    private Mode mode = Mode.FIXED;
    private float minScale = 0.50F;
    private float maxScale = 1.0F;
    private float currentScale = 1.0F;
    private double targetFrameMs = 8.33; // 120 FPS default
    private int frameGenMultiplier = 1;
    private boolean userTargetConfigured = false;
    private int framesSinceLastChange = 0;
    private int consecutiveOverBudget = 0;
    private int consecutiveUnderBudget = 0;

    public void setMode(Mode mode) {
        this.mode = mode == null ? Mode.FIXED : mode;
    }

    public Mode mode() {
        return mode;
    }

    public void setTargetFps(double fps) {
        this.userTargetConfigured = true;
        this.targetFrameMs = 1000.0 / Math.max(30.0, Math.min(240.0, fps));
    }

    /** Sets the default target FPS from the display refresh rate unless the user explicitly chose one. */
    public void setDisplayDefaultTargetFps(double fps) {
        if (!userTargetConfigured) {
            this.targetFrameMs = 1000.0 / Math.max(30.0, Math.min(240.0, fps));
        }
    }

    public void setFrameGenMultiplier(int multiplier) {
        this.frameGenMultiplier = Math.clamp(multiplier, 1, 2);
    }

    public int frameGenMultiplier() {
        return frameGenMultiplier;
    }

    public double targetFps() {
        return 1000.0 / Math.max(1.0, targetFrameMs);
    }

    public void setBounds(float minScale, float maxScale) {
        this.minScale = Math.clamp(minScale, 0.40F, 1.0F);
        this.maxScale = Math.clamp(maxScale, this.minScale, 1.0F);
        this.currentScale = Math.clamp(this.currentScale, this.minScale, this.maxScale);
    }

    public void setFixedScale(float scale) {
        this.currentScale = Math.clamp(scale, minScale, maxScale);
    }

    public float currentScale() {
        return currentScale;
    }

    public int scaledWidth(int displayWidth) {
        return Math.max(64, Math.round(displayWidth * currentScale) & ~1);
    }

    public int scaledHeight(int displayHeight) {
        return Math.max(64, Math.round(displayHeight * currentScale) & ~1);
    }

    /**
     * Updates the dynamic scale factor based on smoothed frame time. Returns {@code true} if the
     * internal render resolution changed.
     */
    public boolean update(double smoothedFrameMs) {
        if (mode != Mode.AUTO_DYNAMIC) {
            return false;
        }
        framesSinceLastChange++;

        // When 2x MetalFX Frame Generation is active, each real rendered frame yields 2 displayed frames,
        // so the real-frame budget doubles (e.g. 16.67 ms real = 120 FPS displayed!).
        double effectiveTargetMs = targetFrameMs * frameGenMultiplier;

        // Step down quickly if consistently over budget; step up slowly to prevent TAA reset thrashing.
        if (smoothedFrameMs > effectiveTargetMs * 1.12) {
            consecutiveOverBudget++;
            consecutiveUnderBudget = 0;
            if (consecutiveOverBudget >= 15 && framesSinceLastChange >= 30 && currentScale > minScale) {
                float next = Math.max(minScale, quantize(currentScale - 0.05F));
                if (next != currentScale) {
                    currentScale = next;
                    framesSinceLastChange = 0;
                    consecutiveOverBudget = 0;
                    return true;
                }
            }
        } else if (smoothedFrameMs < effectiveTargetMs * 0.80) {
            consecutiveUnderBudget++;
            consecutiveOverBudget = 0;
            if (consecutiveUnderBudget >= 90 && framesSinceLastChange >= 180 && currentScale < maxScale) {
                float next = Math.min(maxScale, quantize(currentScale + 0.05F));
                if (next != currentScale) {
                    currentScale = next;
                    framesSinceLastChange = 0;
                    consecutiveUnderBudget = 0;
                    return true;
                }
            }
        } else {
            consecutiveOverBudget = Math.max(0, consecutiveOverBudget - 1);
            consecutiveUnderBudget = Math.max(0, consecutiveUnderBudget - 1);
        }
        return false;
    }

    private static float quantize(float scale) {
        return Math.round(scale * 20.0F) / 20.0F;
    }
}
