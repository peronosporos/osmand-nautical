package net.osmand.plus.plugins.nautical.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for AisCollisionWedgeGeometry, the pure collision-wedge band
 * math extracted from NauticalAisLayer in the U41 god-class split. The
 * extraction also fixed a sign inversion: the pre-split code flagged
 * headings whose CPA lay in the past and skipped real collision courses.
 */
class AisCollisionWedgeGeometryTest {

    private val safeCpaM = 500.0

    @Test
    fun headOnTargetDeadAheadIsFlagged() {
        // Own 5 m/s, target 1 km dead ahead (bearing 0) also closing at
        // 5 m/s on reciprocal course 180: heading 0 is a collision course.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 5.0,
            targetSogMps = 5.0,
            targetCogDeg = 180.0,
            targetBearingDeg = 0.0,
            distM = 1000.0,
            safeCpaM = safeCpaM
        )
        assertNotNull(band)
        val b = band!!
        assertEquals(0.0, b.first, 1e-9)
        // The flagged set wraps through north (both slightly-west and
        // slightly-east of 000 stay within 500 m), so the single min..max
        // band reported by the sweep reaches far around; heading 0 itself
        // must be the lower edge. (The pre-existing painter draws one arc
        // min..max and does not model the wrap-around gap.)
        assertTrue(
            "near-north headings on both sides of 000 must be flagged",
            b.second > 350.0
        )
    }

    @Test
    fun recedingTargetAsternIsNotFlagged() {
        // Target 1 km dead astern (bearing 180) sailing away at 5 m/s while
        // own top speed is 5 m/s: no heading can produce a future CPA.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 5.0,
            targetSogMps = 5.0,
            targetCogDeg = 180.0,
            targetBearingDeg = 180.0,
            distM = 1000.0,
            safeCpaM = safeCpaM
        )
        assertNull(band)
    }

    @Test
    fun overtakingChaseIsFlagged() {
        // Target 1 km astern sailing away at 5 m/s, own capable of 8 m/s:
        // the overtaking heading (180) closes to near-zero CPA.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 8.0,
            targetSogMps = 5.0,
            targetCogDeg = 180.0,
            targetBearingDeg = 180.0,
            distM = 1000.0,
            safeCpaM = safeCpaM
        )
        assertNotNull(band)
        val b = band!!
        assertTrue(
            "overtaking heading 180 must be inside the band",
            b.first <= 180.0 && 180.0 <= b.second
        )
    }

    @Test
    fun crossingCourseIsFlagged() {
        // Target 1 km on the bow at bearing 45, crossing on course 225 at
        // 5 m/s; own on heading 45 at 5 m/s meets it at near-zero CPA.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 5.0,
            targetSogMps = 5.0,
            targetCogDeg = 225.0,
            targetBearingDeg = 45.0,
            distM = 1000.0,
            safeCpaM = safeCpaM
        )
        assertNotNull(band)
        val b = band!!
        assertTrue(
            "collision heading 45 must be inside the band",
            b.first <= 45.0 && 45.0 <= b.second
        )
    }

    @Test
    fun tightSafeCpaNarrowsCrossingBand() {
        // Same crossing geometry with a 30 m safe CPA: heading 45 still
        // intercepts exactly, but its 3-degree neighbours (CPA 26.2 m)
        // drop out, so the band narrows to exactly (42, 48).
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 5.0,
            targetSogMps = 5.0,
            targetCogDeg = 225.0,
            targetBearingDeg = 45.0,
            distM = 1000.0,
            safeCpaM = 30.0
        )
        assertNotNull(band)
        val b = band!!
        assertEquals(42.0, b.first, 1e-9)
        assertEquals(48.0, b.second, 1e-9)
    }

    @Test
    fun tooSlowToReachWithinWindowIsNotFlagged() {
        // Stationary target 2 km abeam; own can only make 0.1 m/s, so no
        // heading gets within 500 m inside the 30-minute window.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 0.1,
            targetSogMps = 0.0,
            targetCogDeg = 0.0,
            targetBearingDeg = 90.0,
            distM = 2000.0,
            safeCpaM = safeCpaM
        )
        assertNull(band)
    }

    @Test
    fun stationaryTargetAheadIsFlaggedWhenApproachable() {
        // Stationary target 1 km abeam, own at 5 m/s: driving straight at it
        // (heading 90) is a collision course inside the window.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 5.0,
            targetSogMps = 0.0,
            targetCogDeg = 0.0,
            targetBearingDeg = 90.0,
            distM = 1000.0,
            safeCpaM = safeCpaM
        )
        assertNotNull(band)
        val b = band!!
        assertTrue(
            "heading straight at the target (90) must be inside the band",
            b.first <= 90.0 && 90.0 <= b.second
        )
    }
}
