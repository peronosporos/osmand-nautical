package net.osmand.plus.plugins.nautical.utils

import kotlin.math.pow

/**
 * Dynamic Leeway Model based on heel angle and boat speed.
 * Formula: Leeway_angle = K * (Heel_Angle / STW^2)
 */
object LeewayCalculator {

    private const val MIN_STW_KNOTS = 0.5
    private const val MS_TO_KNOTS = 1.94384

    /**
     * Calculates leeway in Radians.
     * @param heelRadians Current vessel heel (roll).
     * @param stwMs Speed through water in m/s.
     * @param coefficient K value (Nautical Leeway Coefficient) in degrees.
     * @return Leeway angle in Radians.
     */
    fun calculateLeewayRadians(heelRadians: Double, stwMs: Double, coefficient: Float): Double {
        if (stwMs < 0.0) return 0.0
        
        val stwKnots = stwMs * MS_TO_KNOTS
        val heelDegrees = Math.toDegrees(heelRadians) // Keep sign
        
        // Decay smoothly to 0 if STW is very low to avoid division by zero
        if (stwKnots < MIN_STW_KNOTS) {
            val factor = stwKnots / MIN_STW_KNOTS
            val peakLeeway = coefficient.toDouble() * (heelDegrees / MIN_STW_KNOTS.pow(2.0))
            return Math.toRadians(peakLeeway * factor)
        }
        
        val leewayDegrees = coefficient.toDouble() * (heelDegrees / stwKnots.pow(2.0))
        return Math.toRadians(leewayDegrees)
    }

    /**
     * E88 (EB12-01/EB12-11): the WIND-ANGLE leeway heuristic previously
     * inlined at three call sites (the sailing workflow engine, the autopilot
     * feedforward and the DR vector) now lives ONCE here. The formula is
     * coefficient * sin(TWA) / (STW^2 + 0.1) with STW in m/s, clamped to
     * +/-20 degrees - the pre-E88 DR copy clamped to +/-15 and is now unified
     * (a documented change; the two differ only beyond the old clamp).
     * The COEFFICIENT channel stays per-site and is an honest recorded
     * divergence: the workflow and autopilot sites read the "kLeeway" custom
     * property (default 5.0) while the DR site reads the registered
     * NAUTICAL_LEEWAY_COEFFICIENT setting - whose DEFAULT IS 0.0f, i.e.
     * leeway disabled until the user sets it - so unifying the channel is a
     * behavior decision, not a refactor (the E44 one-id-wins rule applies
     * once you pick). calculateLeewayRadians above is the OTHER (heel-based)
     * model and is unchanged.
     */
    fun calculateWindAngleLeewayDeg(twaRad: Double, stwMs: Double, coefficientDeg: Double): Double {
        return (coefficientDeg * (kotlin.math.sin(twaRad) / (stwMs * stwMs + 0.1))).coerceIn(-20.0, 20.0)
    }
}
