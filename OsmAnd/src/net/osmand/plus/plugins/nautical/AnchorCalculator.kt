package net.osmand.plus.plugins.nautical

import net.osmand.data.LatLon
import net.osmand.util.MapUtils

/**
 * Utility for anchor watch calculations.
 */
object AnchorCalculator {

    /**
     * Computes the recommended rode length.
     * rodeLength = (waterDepth + tideRise + freeboardHeight + bowRollerHeight) * scopeRatio
     *
     * Semantics (EB11-01 convergence): freeboardHeight is the deck/gunwale height
     * above the waterline, bowRollerHeight is the rode exit (bow roller) height
     * ABOVE THE DECK, so the rode exits at freeboardHeight + bowRollerHeight
     * above the water. The default 0.0 preserves the historical three-term
     * behavior for pre-existing callers; the anchor dialog passes its persisted
     * roller height so the dialog, the calculator and the HUD converge.
     */
    fun calculateRodeLength(
        waterDepth: Double,
        tideRise: Double,
        freeboardHeight: Double,
        scopeRatio: Double,
        bowRollerHeight: Double = 0.0,
    ): Double {
        return (waterDepth + tideRise + freeboardHeight + bowRollerHeight) * scopeRatio
    }

    /**
     * Centralized scope recommendation based on wind and user settings.
     */
    fun calculateRecommendedScope(
        windSpeedMs: Double,
        userPreferredRatio: Float
    ): Double {
        val baseRatio = userPreferredRatio.toDouble().coerceAtLeast(3.0)
        // Adjust for high wind (> 20 knots / 10 m/s)
        return if (windSpeedMs > 10.0) {
            (baseRatio + 2.0).coerceAtLeast(7.0)
        } else {
            baseRatio
        }
    }

    /**
     * Calculates the total watch radius.
     * R_total = Rode_Length + Bow_Offset + Safety_Margin
     */
    fun calculateTotalRadius(
        rodeLength: Double,
        bowOffset: Double,
        safetyMargin: Double
    ): Double {
        return rodeLength + bowOffset + safetyMargin
    }

    /**
     * Adjusts the anchor drop position forward from the vessel's current position
     * by the bowOffset along the current heading vector.
     */
    fun calculateAnchorDrop(
        currentLat: Double,
        currentLon: Double,
        headingTrueDeg: Double,
        bowOffsetMeters: Double
    ): LatLon {
        if (bowOffsetMeters <= 0) return LatLon(currentLat, currentLon)
        
        // MapUtils.greatCircleDestinationPoint takes the distance first and
        // the bearing in DEGREES (it converts internally).
        return MapUtils.greatCircleDestinationPoint(currentLat, currentLon, bowOffsetMeters, headingTrueDeg)
    }
}
