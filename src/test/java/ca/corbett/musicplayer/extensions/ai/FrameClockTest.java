package ca.corbett.musicplayer.extensions.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FrameClock drives all elapsed-time-based motion in these visualizers, so its contract
 * (monotonic deltas, clamping of long stalls, reset semantics) is worth pinning down.
 */
class FrameClockTest {

    @Test
    void tick_withNoPriorTick_shouldReturnZeroAndLeaveElapsedAtZero() {
        // GIVEN a freshly constructed clock:
        FrameClock clock = new FrameClock();

        // WHEN it is ticked for the first time,
        // THEN there is no prior tick to measure against, so it returns zero and the
        //      first rendered frame is a clean static frame:
        assertEquals(0f, clock.tick());
        assertEquals(0.0, clock.elapsedSeconds());
    }

    @Test
    void tick_afterSleep_shouldReportApproximatelyElapsedSeconds() throws InterruptedException {
        // GIVEN a clock that has already ticked once:
        FrameClock clock = new FrameClock();
        clock.tick();

        // WHEN we sleep briefly and tick again,
        // THEN the delta should be close to the sleep duration (loosely bounded, because
        //      the JVM scheduler gets a vote):
        Thread.sleep(60);
        float delta = clock.tick();
        assertTrue(delta >= 0.05f && delta <= 0.25f, "unexpected delta: " + delta);
        assertTrue(clock.elapsedSeconds() >= 0.05, "elapsed should have advanced");
    }

    @Test
    void tick_afterStallLongerThanMaxDelta_shouldClampToMaxDelta() throws InterruptedException {
        // GIVEN a clock whose render loop stalled (window occluded, GC pause, etc.):
        FrameClock clock = new FrameClock();
        clock.tick();

        // WHEN the next tick arrives after a stall longer than the clamp window,
        // THEN the delta is clamped so animations don't teleport on resume:
        Thread.sleep(400);
        float delta = clock.tick();
        assertEquals(0.25f, delta, 0.001f);
    }

    @Test
    void reset_shouldZeroElapsedAndMakeNextTickReturnZero() {
        // GIVEN a clock that has been ticking:
        FrameClock clock = new FrameClock();
        clock.tick();
        clock.tick();

        // WHEN it is reset (as initialize() does between runs),
        // THEN elapsed returns to zero and the first tick after reset is zero again:
        clock.reset();
        assertEquals(0.0, clock.elapsedSeconds());
        assertEquals(0f, clock.tick());
    }
}