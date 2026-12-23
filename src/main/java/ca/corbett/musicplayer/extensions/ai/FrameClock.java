package ca.corbett.musicplayer.extensions.ai;

/**
 * Tracks render-loop timing so visualizer animation can advance by elapsed time instead
 * of by frame count.
 * <p>
 * Why this exists: the host application does not (yet) pass delta time into
 * {@code renderFrame()}, and visualizers that advance state by a fixed per-frame
 * increment run at different speeds on different hardware — a latent correctness bug
 * that becomes very visible once the Java2D pipeline changes the achieved frame rate
 * (see visualizer_improvements.md §2.4 and §4.5). This clock gives every visualizer
 * the same monotonic, wall-clock-adjustment-proof timing source.
 * <p>
 * Usage contract: call {@link #tick()} exactly once per renderFrame() call, on the
 * render thread only (which is how the host already invokes visualizers). Not thread-safe.
 */
final class FrameClock {

    /**
     * Upper bound on a single delta. If the visualization window is occluded, minimized,
     * or the render loop is otherwise starved for a while, the first frame back would
     * otherwise teleport every animation by the entire stall duration. Clamping trades
     * a little time accuracy for stable-looking motion.
     */
    private static final float MAX_DELTA_SECONDS = 0.25f;

    private long lastTickNanos = -1L;
    private double elapsedSeconds;

    /**
     * Advances the clock and returns the number of seconds elapsed since the previous
     * tick, clamped to {@link #MAX_DELTA_SECONDS}. The very first tick returns 0
     * (nothing has moved yet), so the first rendered frame is a clean static frame.
     */
    float tick() {
        long nowNanos = System.nanoTime();
        if (lastTickNanos < 0) {
            lastTickNanos = nowNanos;
            return 0f;
        }
        float deltaSeconds = (nowNanos - lastTickNanos) / 1_000_000_000f;
        lastTickNanos = nowNanos;
        if (deltaSeconds > MAX_DELTA_SECONDS) {
            deltaSeconds = MAX_DELTA_SECONDS;
        }
        else if (deltaSeconds < 0f) {
            // nanoTime() is monotonic on supported platforms, but trust nothing at 3am:
            deltaSeconds = 0f;
        }
        elapsedSeconds += deltaSeconds;
        return deltaSeconds;
    }

    /**
     * Total seconds since the clock was last reset. Useful for continuous sine-wave
     * phases (drift, pulse, twinkle) that should not be integrated per frame.
     * A double is deliberate: visualizers can run for days, and float phase accumulation
     * degrades in precision long before anyone closes the music player.
     */
    double elapsedSeconds() {
        return elapsedSeconds;
    }

    /** Restarts the clock. Call this from initialize() so a re-initialized visualizer
     * doesn't inherit timing state from its previous run. */
    void reset() {
        lastTickNanos = -1L;
        elapsedSeconds = 0;
    }
}