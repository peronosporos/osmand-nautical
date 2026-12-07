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
        // The flagged set wraps through north (303..357 plus 000..060), so
        // the U42 wrap-aware band is reported across the wrap instead of a
        // near-full-circle min..max sweep: exactly (303, 420).
        assertEquals(303.0, b.first, 1e-9)
        assertEquals(420.0, b.second, 1e-9)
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
        // Flagged set wraps through north (345..357 plus 000..105): the
        // wrap-aware band is exactly (345, 465), and heading 45 sits inside
        // it as 45 + 360 = 405.
        assertEquals(345.0, b.first, 1e-9)
        assertEquals(465.0, b.second, 1e-9)
        assertTrue(
            "collision heading 45 must be inside the wrapped band",
            b.first <= 405.0 && 405.0 <= b.second
        )
    }

    @Test
    fun wrappedBandDoesNotSweepTheFullCircle() {
        // The pre-U42 band for the head-on geometry was (0, 357), a 357
        // degree arc that painted nearly the whole compass rose including
        // the unflagged southern gap; the wrap-aware band sweeps only the
        // flagged northern lobes.
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 5.0,
            targetSogMps = 5.0,
            targetCogDeg = 180.0,
            targetBearingDeg = 0.0,
            distM = 1000.0,
            safeCpaM = 500.0
        )
        assertNotNull(band)
        val sweep = band!!.second - band.first
        assertTrue("wrapped band sweep must stay narrow, was $sweep", sweep <= 120.0)
    }

    @Test
    fun unwrappedBandsKeepPlainMinMax() {
        // Overtaking chase flags a contiguous southern band; no wrap, so
        // the band stays a plain min..max (171, 189).
        val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
            ownSpeedMps = 8.0,
            targetSogMps = 5.0,
            targetCogDeg = 180.0,
            targetBearingDeg = 180.0,
            distM = 1000.0,
            safeCpaM = 500.0
        )
        assertNotNull(band)
        val b = band!!
        assertEquals(171.0, b.first, 1e-9)
        assertEquals(189.0, b.second, 1e-9)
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
