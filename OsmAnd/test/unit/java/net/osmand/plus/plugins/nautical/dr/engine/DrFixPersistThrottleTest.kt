package net.osmand.plus.plugins.nautical.dr.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrFixPersistThrottleTest {

    @Test
    fun `first check persists immediately`() {
        val throttle = DrFixPersistThrottle()
        assertTrue(throttle.shouldPersist(1_000_000L))
    }

    @Test
    fun `checks within the interval are suppressed`() {
        val throttle = DrFixPersistThrottle()
        assertTrue(throttle.shouldPersist(1_000_000L))
        assertFalse(throttle.shouldPersist(1_000_000L + 1_000))
        assertFalse(throttle.shouldPersist(1_000_000L + 4_999))
    }

    @Test
    fun `check at the interval boundary persists`() {
        val throttle = DrFixPersistThrottle()
        assertTrue(throttle.shouldPersist(1_000_000L))
        // Exactly one interval later is allowed (inclusive boundary).
        assertTrue(throttle.shouldPersist(1_000_000L + DrFixPersistThrottle.PERSIST_INTERVAL_MS))
    }

    @Test
    fun `suppressed checks do not extend the interval`() {
        val throttle = DrFixPersistThrottle()
        assertTrue(throttle.shouldPersist(1_000_000L))
        // Suppressed check 2 s later must not restart the clock.
        assertFalse(throttle.shouldPersist(1_000_000L + 2_000))
        // So 5 s after the ACTUAL persist, the next write is due.
        assertTrue(throttle.shouldPersist(1_000_000L + DrFixPersistThrottle.PERSIST_INTERVAL_MS))
    }

    @Test
    fun `reset forces the next check to persist`() {
        val throttle = DrFixPersistThrottle()
        assertTrue(throttle.shouldPersist(1_000_000L))
        assertFalse(throttle.shouldPersist(1_000_000L + 1_000))
        throttle.reset()
        assertTrue(throttle.shouldPersist(1_000_000L + 2_000))
    }

    @Test
    fun `default interval matches the documented five-second cadence`() {
        val throttle = DrFixPersistThrottle()
        assertTrue(throttle.shouldPersist(0L))
        assertFalse(throttle.shouldPersist(4_999L))
        assertTrue(throttle.shouldPersist(5_000L))
    }
}
