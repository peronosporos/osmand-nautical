package net.osmand.plus.plugins.nautical.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for SignalKDiagnosticsTracker, the per-path rate, age, and
 * dropout bookkeeping extracted from SignalKDiagnosticsFragment in the
 * U47 diagnostics polish round. The extraction also fixed a display
 * honesty defect: the fragment previously kept the last measured Hz rate
 * for paths that had stopped updating, so a dead feed could still read
 * as if data was flowing. Numeric expectations below were modeled in
 * Python against the same algorithm before being written down.
 */
class SignalKDiagnosticsTrackerTest {

    @Test
    fun firstObserveInitializesSampleClockWithoutRateSweep() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(mapOf("navigation.position" to 1_000_000L), 1_000_000L)
        // No completed sample interval yet, so no rate has been measured.
        assertEquals(0.0, tracker.rateFor("navigation.position"), 1e-12)
        assertEquals(1_000_000L, tracker.lastUpdateFor("navigation.position"))
        assertEquals(0, tracker.dropoutCount("navigation.position"))
    }

    @Test
    fun flowingPathRateMatchesCountOverInterval() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(mapOf("navigation.position" to 1_000_000L), 1_000_000L)
        // One update observed over a 1.1 s interval: 1 / 1.1 Hz.
        tracker.observe(mapOf("navigation.position" to 1_001_000L), 1_001_100L)
        assertEquals(1.0 / 1.1, tracker.rateFor("navigation.position"), 1e-12)

        // One update observed over a 4.5 s interval: 1 / 4.5 Hz.
        val slow = SignalKDiagnosticsTracker()
        slow.observe(mapOf("navigation.speedOverGround" to 5_000L), 5_000L)
        slow.observe(mapOf("navigation.speedOverGround" to 9_500L), 9_500L)
        assertEquals(1.0 / 4.5, slow.rateFor("navigation.speedOverGround"), 1e-12)
    }

    @Test
    fun stoppedPathReportsZeroHzNotLastRate() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(mapOf("navigation.position" to 1_000_000L), 1_000_000L)
        tracker.observe(mapOf("navigation.position" to 1_001_000L), 1_001_100L)
        assertEquals(1.0 / 1.1, tracker.rateFor("navigation.position"), 1e-12)
        // Path stops: the timestamps map keeps carrying the old value, so
        // no new update is counted and the next sweep must zero the rate
        // instead of keeping the last measured one.
        tracker.observe(mapOf("navigation.position" to 1_001_000L), 1_002_100L)
        assertEquals(0.0, tracker.rateFor("navigation.position"), 1e-12)
        // The last update timestamp is still remembered for age display.
        assertEquals(1_001_000L, tracker.lastUpdateFor("navigation.position"))
    }

    @Test
    fun absentPathZeroesRateWithoutCountingDropout() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(mapOf("a" to 0L, "b" to 0L), 1_000L)
        tracker.observe(mapOf("a" to 1_000L, "b" to 1_000L), 2_100L)
        assertEquals(1.0 / 1.1, tracker.rateFor("a"), 1e-12)
        assertEquals(1.0 / 1.1, tracker.rateFor("b"), 1e-12)
        // Path b disappears from the timestamps map entirely: its rate is
        // zeroed, but no dropout is counted because no new timestamp was
        // seen for it, and its last update survives.
        tracker.observe(mapOf("a" to 2_000L), 3_100L)
        assertEquals(1.0, tracker.rateFor("a"), 1e-12)
        assertEquals(0.0, tracker.rateFor("b"), 1e-12)
        assertEquals(1_000L, tracker.lastUpdateFor("b"))
        assertEquals(0, tracker.dropoutCount("b"))
    }

    @Test
    fun dropoutCountedOnlyWhenGapExceedsThreshold() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(mapOf("navigation.headingTrue" to 10_000L), 20_000L)
        // A 3000 ms gap is exactly at the threshold and is not a dropout.
        tracker.observe(mapOf("navigation.headingTrue" to 13_000L), 21_000L)
        assertEquals(0, tracker.dropoutCount("navigation.headingTrue"))
        // A 3001 ms gap crosses the threshold and counts once.
        tracker.observe(mapOf("navigation.headingTrue" to 16_001L), 22_000L)
        assertEquals(1, tracker.dropoutCount("navigation.headingTrue"))
        // A later regular update does not add another dropout.
        tracker.observe(mapOf("navigation.headingTrue" to 17_001L), 23_000L)
        assertEquals(1, tracker.dropoutCount("navigation.headingTrue"))
    }

    @Test
    fun snapshotRestoreRoundtripPreservesCounters() {
        val original = SignalKDiagnosticsTracker()
        original.observe(mapOf("navigation.position" to 1_000_000L), 1_000_000L)
        original.observe(mapOf("navigation.position" to 1_001_000L), 1_001_100L)
        // Third observation with a 4000 ms gap: one dropout, and the rate
        // is re-measured over the new 3.9 s interval (1 / 3.9 Hz).
        original.observe(mapOf("navigation.position" to 1_005_000L), 1_005_000L)
        assertEquals(1, original.dropoutCount("navigation.position"))
        assertEquals(1.0 / 3.9, original.rateFor("navigation.position"), 1e-12)

        val restored = SignalKDiagnosticsTracker()
        restored.restore(
            original.dropoutsSnapshot(),
            original.lastUpdatesSnapshot(),
            original.ratesSnapshot()
        )
        assertEquals(1.0 / 3.9, restored.rateFor("navigation.position"), 1e-12)
        assertEquals(1_005_000L, restored.lastUpdateFor("navigation.position"))
        assertEquals(1, restored.dropoutCount("navigation.position"))
        // Ages are immediately correct after restore, before any new
        // observation arrives.
        assertEquals(5.9, restored.ageSecondsFor("navigation.position", 1_010_900L), 1e-9)
        // An unknown path reports a negative age (never observed).
        assertEquals(-1.0, restored.ageSecondsFor("navigation.courseOverGroundTrue", 1_010_900L), 1e-9)
    }

    @Test
    fun exportMetricsLinesAreSortedAndHonest() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(
            mapOf("navigation.speedOverGround" to 1_000L, "navigation.position" to 1_000L),
            1_000L
        )
        tracker.observe(
            mapOf("navigation.speedOverGround" to 2_000L, "navigation.position" to 2_000L),
            2_100L
        )
        val lines = tracker.exportMetricsLines(22_000L)
        assertEquals(2, lines.size)
        assertEquals(
            "navigation.position: rate 0.9 Hz, age 20.0s (stale), dropouts 0",
            lines[0]
        )
        assertEquals(
            "navigation.speedOverGround: rate 0.9 Hz, age 20.0s (stale), dropouts 0",
            lines[1]
        )
    }

    @Test
    fun exportMarksFreshPathsAndNeverReceivedPaths() {
        val tracker = SignalKDiagnosticsTracker()
        tracker.observe(mapOf("navigation.position" to 1_000L), 1_000L)
        tracker.observe(mapOf("navigation.position" to 2_000L), 2_100L)
        // Fresh path (age below the 5 s stale threshold) has no stale mark.
        val fresh = tracker.exportMetricsLines(4_000L)
        assertEquals(1, fresh.size)
        assertEquals("navigation.position: rate 0.9 Hz, age 2.0s, dropouts 0", fresh[0])

        // A restored zero timestamp is reported as never received.
        val restored = SignalKDiagnosticsTracker()
        restored.restore(
            emptyMap(),
            mapOf("navigation.headingTrue" to 0L),
            emptyMap()
        )
        val never = restored.exportMetricsLines(10_000L)
        assertEquals(listOf("navigation.headingTrue: no telemetry received"), never)
    }
}
