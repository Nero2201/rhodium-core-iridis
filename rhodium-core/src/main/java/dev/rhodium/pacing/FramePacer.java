package dev.rhodium.pacing;

/**
 * Apple Silicon ProMotion frame pacer targeting stable 120 FPS (8.33 ms) frametimes.
 * Tracks EMA frame duration, detects display refresh granularity, and computes optimal
 * {@code presentDrawable:afterMinimumDuration:} values to avoid ProMotion beat-frequency stutter.
 */
public final class FramePacer {
    public enum PacingMode {
        PROMOTION_AUTO,
        VSYNC_STANDARD,
        LOW_LATENCY
    }

    private PacingMode pacingMode = PacingMode.PROMOTION_AUTO;
    private double minRefreshInterval = 1.0 / 120.0;
    private double maxRefreshInterval = 1.0 / 60.0;
    private double granularity = 0.0;
    private double emaFrameMs = 8.33;
    private long lastFrameStartNs = 0L;
    private double lastFrameMs = 8.33;

    public void configureDisplay(double minIntervalSec, double maxIntervalSec, double granularitySec) {
        this.minRefreshInterval = minIntervalSec > 0.0 ? minIntervalSec : (1.0 / 60.0);
        this.maxRefreshInterval = maxIntervalSec >= this.minRefreshInterval ? maxIntervalSec : this.minRefreshInterval;
        this.granularity = Math.max(0.0, granularitySec);
    }

    public void onFrameBegin() {
        long now = System.nanoTime();
        if (lastFrameStartNs != 0L) {
            double dtMs = (now - lastFrameStartNs) / 1e6;
            if (dtMs > 0.1 && dtMs < 250.0) {
                this.lastFrameMs = dtMs;
                this.emaFrameMs = this.emaFrameMs * 0.90 + dtMs * 0.10;
            }
        }
        this.lastFrameStartNs = now;
    }

    public double targetFps() {
        return 1.0 / minRefreshInterval;
    }

    public double targetFrameMs() {
        return minRefreshInterval * 1000.0;
    }

    public double smoothedFrameMs() {
        return emaFrameMs;
    }

    public double lastFrameMs() {
        return lastFrameMs;
    }

    public PacingMode pacingMode() {
        return pacingMode;
    }

    public void setPacingMode(PacingMode mode) {
        this.pacingMode = mode != null ? mode : PacingMode.PROMOTION_AUTO;
    }

    /**
     * Returns the minimum presentation duration in seconds for {@code CAMetalDrawable} pacing,
     * quantized to ProMotion refresh granularity when available.
     */
    public double presentMinDuration(boolean vsync) {
        if (!vsync || pacingMode != PacingMode.PROMOTION_AUTO) {
            return 0.0;
        }
        double targetSec = minRefreshInterval;
        if (granularity > 0.0) {
            double smoothedSec = emaFrameMs / 1000.0;
            if (smoothedSec > minRefreshInterval * 1.15) {
                double steps = Math.ceil(smoothedSec / granularity);
                targetSec = Math.min(maxRefreshInterval, Math.max(minRefreshInterval, steps * granularity));
            }
        }
        // Slightly below the refresh boundary so the compositor latches cleanly on the intended VBlank.
        return Math.max(0.0, targetSec * 0.92);
    }
}
