package net.osmand.plus.plugins.nautical.ui

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure geometry extracted from NauticalAisLayer.drawAisCollisionWedges in the
 * U41 god-class split round. Sweeps candidate own-vessel headings in 3-degree
 * steps and returns the band of headings whose relative-motion CPA against the
 * given target falls inside the safe CPA radius within a 30-minute window.
 * Returns null when no heading produces a collision-course CPA.
 */
object AisCollisionWedgeGeometry {

    const val SWEEP_STEP_DEG = 3
    const val TCPA_WINDOW_SEC = 1800.0
    const val MIN_REL_V2 = 0.01

    /**
     * @return (minHeadingDeg, maxHeadingDeg) of the collision-course band, or null.
     */
    fun computeSafeHeadingBand(
        ownSpeedMps: Double,
        targetSogMps: Double,
        targetCogDeg: Double,
        targetBearingDeg: Double,
        distM: Double,
        safeCpaM: Double
    ): Pair<Double, Double>? {
        val targetVx = targetSogMps * sin(Math.toRadians(targetCogDeg))
        val targetVy = targetSogMps * cos(Math.toRadians(targetCogDeg))
        val dx = distM * sin(Math.toRadians(targetBearingDeg))
        val dy = distM * cos(Math.toRadians(targetBearingDeg))

        var minCollisionAngle: Double? = null
        var maxCollisionAngle: Double? = null

        var hDeg = 0
        while (hDeg < 360) {
            val ownVx = ownSpeedMps * sin(Math.toRadians(hDeg.toDouble()))
            val ownVy = ownSpeedMps * cos(Math.toRadians(hDeg.toDouble()))
            val relVx = ownVx - targetVx
            val relVy = ownVy - targetVy
            val relV2 = relVx * relVx + relVy * relVy

            if (relV2 > MIN_REL_V2) {
                // (dx, dy) is the target's position in the own-vessel frame;
                // relV is the own velocity relative to the target, so the
                // target's relative track is r(t) = d - relV * t and the
                // closest approach is at t* = (d . relV) / |relV|^2.
                // (The pre-extraction layer code negated t* and projected
                // d + relV * t instead, which flags headings whose CPA lies
                // in the past and skips real collision courses: a head-on
                // target dead ahead was never flagged. Found during the U41
                // verbatim extraction; fixed here, JVM-tested.)
                val tcpaSec = (dx * relVx + dy * relVy) / relV2
                if (tcpaSec > 0 && tcpaSec < TCPA_WINDOW_SEC) {
                    val cpaX = dx - relVx * tcpaSec
                    val cpaY = dy - relVy * tcpaSec
                    val cpaDist = sqrt(cpaX * cpaX + cpaY * cpaY)
                    if (cpaDist < safeCpaM) {
                        if (minCollisionAngle == null || hDeg < minCollisionAngle) minCollisionAngle = hDeg.toDouble()
                        if (maxCollisionAngle == null || hDeg > maxCollisionAngle) maxCollisionAngle = hDeg.toDouble()
                    }
                }
            }
            hDeg += SWEEP_STEP_DEG
        }

        if (minCollisionAngle != null && maxCollisionAngle != null) {
            return minCollisionAngle to maxCollisionAngle
        }
        return null
    }
}
