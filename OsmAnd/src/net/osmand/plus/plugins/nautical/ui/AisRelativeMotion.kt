package net.osmand.plus.plugins.nautical.ui

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure relative-motion math extracted from
 * NauticalAisLayer.drawRelativeMotionVectors in the U41 god-class split
 * round. Computes the relative velocity of a target with respect to the own
 * vessel using north-referenced (x = east, y = north) components.
 */
object AisRelativeMotion {

    const val VECTOR_DURATION_SEC = 360.0 // 6-minute standard motion vector
    const val MIN_REL_SPEED_MPS = 0.1

    /** Relative velocity components (x = east, y = north) in m/s. */
    fun relativeVelocity(
        targetSogMps: Double,
        targetCogDeg: Double,
        ownSogMps: Double,
        ownCogDeg: Double
    ): Pair<Double, Double> {
        val ownVx = ownSogMps * sin(Math.toRadians(ownCogDeg))
        val ownVy = ownSogMps * cos(Math.toRadians(ownCogDeg))
        val targetVx = targetSogMps * sin(Math.toRadians(targetCogDeg))
        val targetVy = targetSogMps * cos(Math.toRadians(targetCogDeg))
        return (targetVx - ownVx) to (targetVy - ownVy)
    }

    /** Relative speed in m/s (always >= 0). */
    fun relativeSpeedMps(
        targetSogMps: Double,
        targetCogDeg: Double,
        ownSogMps: Double,
        ownCogDeg: Double
    ): Double {
        val (relVx, relVy) = relativeVelocity(targetSogMps, targetCogDeg, ownSogMps, ownCogDeg)
        return sqrt(relVx * relVx + relVy * relVy)
    }

    /**
     * Relative motion heading in degrees true, normalized to [0, 360), or
     * null when the relative speed is below [MIN_REL_SPEED_MPS] (the original
     * drawing code skips such targets instead of drawing a degenerate dot).
     */
    fun relativeHeadingDeg(
        targetSogMps: Double,
        targetCogDeg: Double,
        ownSogMps: Double,
        ownCogDeg: Double
    ): Double? {
        val (relVx, relVy) = relativeVelocity(targetSogMps, targetCogDeg, ownSogMps, ownCogDeg)
        val relSpeed = sqrt(relVx * relVx + relVy * relVy)
        if (relSpeed < MIN_REL_SPEED_MPS) return null
        return (Math.toDegrees(atan2(relVx, relVy)) + 360.0) % 360.0
    }
}
