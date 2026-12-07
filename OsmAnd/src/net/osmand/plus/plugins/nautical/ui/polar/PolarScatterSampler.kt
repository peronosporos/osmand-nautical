package net.osmand.plus.plugins.nautical.ui.polar

import kotlin.math.abs

/**
 * Pure sampling rules for the polar scatter recorder.
 *
 * Extracted from PolarRecorderBottomSheet so the exact accept/reject and
 * angle-bounding behavior is JVM-testable without Android UI classes:
 * a sample is accepted only when both true wind angle and speed over ground
 * are present and the boat moves faster than 0.5 kn, the TRUE wind angle is
 * bounded to the symmetric 0-180 degree range, and the speed is converted
 * from m/s to knots.
 */
object PolarScatterSampler {

	const val MS_TO_KNOTS = 1.94384
	const val MIN_SOG_KNOTS = 0.5

	/**
	 * @param trueWindAngleRad TRUE wind angle relative to the bow, in radians.
	 * @param speedOverGroundMs speed over ground, in m/s.
	 * @return the (bounded TWA in degrees, speed in knots) sample, or null when
	 * the telemetry is absent or the vessel is (nearly) stationary.
	 */
	fun sample(trueWindAngleRad: Double?, speedOverGroundMs: Double?): Pair<Double, Double>? {
		if (trueWindAngleRad == null || speedOverGroundMs == null) return null
		val sogKnots = speedOverGroundMs * MS_TO_KNOTS
		if (sogKnots <= MIN_SOG_KNOTS) return null
		val twaDeg = abs(Math.toDegrees(trueWindAngleRad) % 360.0)
		val boundedTwa = if (twaDeg > 180.0) 360.0 - twaDeg else twaDeg
		return Pair(boundedTwa, sogKnots)
	}

	/**
	 * Appends a sample, evicting the OLDEST points so the recorder keeps a
	 * bounded window of [maxPoints] entries (previously the sheet trimmed
	 * by one on every add; the behavior is identical, the eviction is now
	 * explicit and unit-tested).
	 */
	fun append(points: MutableList<Pair<Double, Double>>, sample: Pair<Double, Double>, maxPoints: Int) {
		points.add(sample)
		while (points.size > maxPoints) {
			points.removeAt(0)
		}
	}
}
