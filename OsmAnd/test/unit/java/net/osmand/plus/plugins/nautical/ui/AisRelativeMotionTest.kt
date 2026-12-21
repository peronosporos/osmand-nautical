package net.osmand.plus.plugins.nautical.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM tests for AisRelativeMotion, the pure relative-motion math extracted
 * from NauticalAisLayer.drawRelativeMotionVectors in the U41 split.
 */
class AisRelativeMotionTest {

    @Test
    fun identicalVectorsHaveNoRelativeMotion() {
        assertNull(AisRelativeMotion.relativeHeadingDeg(5.0, 45.0, 5.0, 45.0))
        assertEquals(0.0, AisRelativeMotion.relativeSpeedMps(5.0, 45.0, 5.0, 45.0), 1e-9)
    }

    @Test
    fun reciprocalCoursesDoubleTheSpeed() {
        // Target north at 5 m/s, own south at 5 m/s: relative motion is
        // north at 10 m/s (closing head-on).
        assertEquals(0.0, AisRelativeMotion.relativeHeadingDeg(5.0, 0.0, 5.0, 180.0)!!, 1e-9)
        assertEquals(10.0, AisRelativeMotion.relativeSpeedMps(5.0, 0.0, 5.0, 180.0), 1e-9)
    }

    @Test
    fun stationaryOwnKeepsTargetVector() {
        // Own hove to: target moving east at 3 m/s appears as 3 m/s east.
        assertEquals(90.0, AisRelativeMotion.relativeHeadingDeg(3.0, 90.0, 0.0, 0.0)!!, 1e-9)
        assertEquals(3.0, AisRelativeMotion.relativeSpeedMps(3.0, 90.0, 0.0, 0.0), 1e-9)
    }

    @Test
    fun beamTargetsBearNorthwest() {
        // Target north 2 m/s, own east 2 m/s: relative vector is NW (315).
        assertEquals(315.0, AisRelativeMotion.relativeHeadingDeg(2.0, 0.0, 2.0, 90.0)!!, 1e-9)
        assertEquals(Math.sqrt(8.0), AisRelativeMotion.relativeSpeedMps(2.0, 0.0, 2.0, 90.0), 1e-9)
    }

    @Test
    fun headingIsNormalizedTo360() {
        // Target south (180), own north (0): relative motion is due south.
        val heading = AisRelativeMotion.relativeHeadingDeg(5.0, 180.0, 5.0, 0.0)!!
        assertEquals(180.0, heading, 1e-9)
    }

    @Test
    fun subThresholdRelativeSpeedReturnsNull() {
        // 0.05 m/s relative speed is below the drawing threshold (0.1).
        assertNull(AisRelativeMotion.relativeHeadingDeg(5.05, 90.0, 5.0, 90.0))
    }

    @Test
    fun vectorDurationMatchesSixMinuteStandard() {
        assertEquals(360.0, AisRelativeMotion.VECTOR_DURATION_SEC, 1e-9)
    }
}
