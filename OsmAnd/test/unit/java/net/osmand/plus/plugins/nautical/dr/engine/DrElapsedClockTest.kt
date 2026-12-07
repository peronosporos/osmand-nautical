package net.osmand.plus.plugins.nautical.dr.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class DrElapsedClockTest {

    @Test
    fun `first call returns the nominal step`() {
        val clock = DrElapsedClock()
        assertEquals(500L, clock.elapsedMs(100_000L, 500L))
    }

    @Test
    fun `subsequent calls return the real wall-clock delta`() {
        val clock = DrElapsedClock()
        clock.elapsedMs(100_000L, 500L)
        // A throttled tick 3.25 s later advances 3.25 s, not one fixed step.
        assertEquals(3_250L, clock.elapsedMs(103_250L, 500L))
    }

    @Test
    fun `clock stepped backwards is clamped to zero`() {
        val clock = DrElapsedClock()
        clock.elapsedMs(103_250L, 500L)
        assertEquals(0L, clock.elapsedMs(102_000L, 500L))
    }

    @Test
    fun `reset drops the anchor so the next call is nominal again`() {
        val clock = DrElapsedClock()
        clock.elapsedMs(100_000L, 500L)
        clock.elapsedMs(100_600L, 500L)
        clock.reset()
        // Must not charge the gap back to the old anchor.
        assertEquals(500L, clock.elapsedMs(101_000L, 500L))
    }

    @Test
    fun `anchor seeds the true gap for the next call`() {
        val clock = DrElapsedClock()
        clock.anchor(100_000L)
        // A projection resuming 3.25 s after the anchored fix must charge
        // the full crash gap in one step, not the nominal step.
        assertEquals(3_250L, clock.elapsedMs(103_250L, 500L))
        // Subsequent calls keep using the real delta from the new anchor.
        assertEquals(500L, clock.elapsedMs(103_750L, 500L))
    }

    @Test
    fun `anchor in the future clamps to zero advance`() {
        val clock = DrElapsedClock()
        clock.anchor(105_000L)
        assertEquals(0L, clock.elapsedMs(103_000L, 500L))
    }
}
