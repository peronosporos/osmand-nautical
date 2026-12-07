package net.osmand.plus.plugins.nautical.engine

import java.util.Locale

/**
 * Pure encode/decode for persisted AIS target trails (breadcrumbs).
 *
 * The in-memory trail store in NauticalAisManager is a capped list of
 * (lat, lon) pairs per MMSI; until the U41 backlog round it lived only in
 * process memory, so a track the user had enabled restarted empty after
 * an app restart even though the track toggle itself was persisted.
 * Trails for track-enabled targets are now persisted to the existing
 * nautical_buddies_pref file through this codec, one string per MMSI:
 * "lat,lon;lat,lon;..." with 5-decimal (~1 m) coordinates.
 */
object AisTrailCodec {

    const val MAX_POINTS = 200
    const val PREF_KEY_PREFIX = "ais_trail_"

    fun prefKey(mmsi: Int): String = PREF_KEY_PREFIX + mmsi

    /**
     * Encodes the most recent [MAX_POINTS] points. Coordinates are rounded
     * to 5 decimals (~1.1 m) to keep the persisted string compact.
     */
    fun encode(points: List<Pair<Double, Double>>): String {
        val recent = points.takeLast(MAX_POINTS)
        return recent.joinToString(";") { (lat, lon) ->
            String.format(Locale.US, "%.5f,%.5f", lat, lon)
        }
    }

    /**
     * Decodes a persisted trail. Malformed tokens are skipped (not fatal),
     * invalid coordinates are dropped, and the result is capped at
     * [MAX_POINTS] points, mirroring the in-memory cap.
     */
    fun decode(raw: String?): List<Pair<Double, Double>> {
        if (raw.isNullOrBlank()) return emptyList()
        val result = mutableListOf<Pair<Double, Double>>()
        for (token in raw.split(';')) {
            if (result.size >= MAX_POINTS) break
            val parts = token.split(',')
            if (parts.size != 2) continue
            val lat = parts[0].trim().toDoubleOrNull() ?: continue
            val lon = parts[1].trim().toDoubleOrNull() ?: continue
            if (lat.isNaN() || lon.isNaN()) continue
            if (!MarineStateConstants.isValidLat(lat) || !MarineStateConstants.isValidLon(lon)) continue
            result.add(lat to lon)
        }
        return result
    }

    /**
     * True when the decoded form of [raw] round-trips to the same points
     * as [points] (after the codec's own rounding). Used by tests; kept
     * pure and side-effect free.
     */
    fun roundTrips(points: List<Pair<Double, Double>>, raw: String): Boolean {
        val expected = points.takeLast(MAX_POINTS).map { (lat, lon) ->
            round5(lat) to round5(lon)
        }
        return decode(raw) == expected
    }

    private fun round5(value: Double): Double {
        return String.format(Locale.US, "%.5f", value).toDouble()
    }
}
