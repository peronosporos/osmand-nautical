package net.osmand.plus.plugins.nautical.tide.model

/**
 * Represents a predicted tide height at a specific time.
 *
 * @property timestamp Unix timestamp in milliseconds.
 * @property heightMeters Predicted water height in meters relative to datum.
 * @property heightAboveDatum Predicted water height in meters relative to datum (usually chart datum).
 * @property meanSeaLevel The mean sea level offset used for this prediction.
 * @property isHighTide True if this prediction represents a local maximum (high tide).
 *
 *  E83 (the dead-field residual): the direction field (radians true) was
 *  REMOVED - declared since the model's introduction but never produced by
 *  any constructor (the engine's extrema sites and the view model's
 *  current-station sites all omit it) and never read anywhere (graph,
 *  currents layer, sheet, fragment: zero references, verified by repo-wide
 *  code search). velocity STAYS: it is load-bearing (produced by the view
 *  model for current stations, consumed by the tide graph with the
 *  m/s -> knots conversion).
 */
data class TidePrediction(
    val timestamp: Long,
    val heightMeters: Double,
    val heightAboveDatum: Double = heightMeters,
    val meanSeaLevel: Double = 0.0,
    val isHighTide: Boolean? = null,
    val velocity: Double? = null // Current speed in m/s
)
