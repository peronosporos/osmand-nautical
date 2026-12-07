package net.osmand.plus.plugins.nautical.ui

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure geometry extracted from NauticalAisLayer.drawAisCollisionWedges in the
 * U41 god-class split round. Sweeps candidate own-vessel headings in 3-degree
 * steps and returns the band of headings whose relative-motion CPA against the
 * given target falls inside the safe CPA radius within a 30-minute window.
 * Returns null when no heading produces a collision-course CPA. When the
 * flagged headings cross north (000 and 357 both flagged), the band is
 * reported across the wrap: first is the smallest flagged heading above
 * 180 and second is the largest flagged heading below 180 plus 360, so
 * the painter's single arc covers only the flagged lobes.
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
        var minAbove180: Double? = null
        var maxBelow180: Double? = null
        var firstHeadingFlagged = false
        var lastHeadingFlagged = false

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
                        if (hDeg == 0) firstHeadingFlagged = true
                        if (hDeg == 357) lastHeadingFlagged = true
                        if (hDeg > 180 && (minAbove180 == null || hDeg < minAbove180)) minAbove180 = hDeg.toDouble()
                        if (hDeg < 180 && (maxBelow180 == null || hDeg > maxBelow180)) maxBelow180 = hDeg.toDouble()
                    }
                }
            }
            hDeg += SWEEP_STEP_DEG
        }

        if (minCollisionAngle != null && maxCollisionAngle != null) {
            // Wrap-aware band (U42 follow-up): when the flagged headings cross
            // north (0 and 357 both flagged), a plain min..max sweep would
            // cover almost the full circle and paint the unflagged gap. The
            // pre-U41 code had the same single-band contract, so instead of
            // introducing multi-band rendering we report the band across the
            // wrap: (smallest flagged > 180 .. largest flagged < 180 + 360).
            // The painter's start/sweep math is angle-continuous, so a band
            // extending past 360 draws correctly.
            if (firstHeadingFlagged && lastHeadingFlagged && minAbove180 != null && maxBelow180 != null) {
                return minAbove180 to (maxBelow180 + 360.0)
            }
            return minCollisionAngle to maxCollisionAngle
        }
        return null
    }
}
