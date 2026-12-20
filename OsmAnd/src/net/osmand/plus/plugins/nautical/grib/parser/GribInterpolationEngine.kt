package net.osmand.plus.plugins.nautical.grib.parser

import kotlin.math.*

/**
 * The class and its four query methods are OPEN (EB1-01/E43b) so the paged
 * engine can subclass and override them with store-backed implementations
 * while every consumer keeps this type; the eager math itself is unchanged.
 */
open class GribInterpolationEngine(private val gridData: GribGridData) {

    private val sortedSteps = gridData.timeSteps.sortedBy { it.timestamp }

    // Mixed-grid files (wind and waves at different resolutions) carry one
    // step per grid, so each parameter interpolates over the steps that
    // actually contain it, using the geometry of the grid it was decoded on.
    private val windSteps = sortedSteps.filter { it.uGrid != null && it.vGrid != null }
    private val pressureSteps = sortedSteps.filter { it.pressureGrid != null }
    private val waveSteps = sortedSteps.filter { it.waveHeightGrid != null && it.waveDirectionGrid != null }
    // EB1-13 (approved): height-only wave data must render even when the file
    // carries no direction field, so the height family filters on height
    // alone (a superset of waveSteps).
    private val waveHeightSteps = sortedSteps.filter { it.waveHeightGrid != null }
    private val currentSteps = sortedSteps.filter { it.currentUGrid != null && it.currentVGrid != null }
    // E63: each new parameter interpolates over the steps that carry it,
    // independently (the mixed-grid rule), mirroring the height-only family.
    private val wavePeriodSteps = sortedSteps.filter { it.wavePeriodGrid != null }
    private val seaTempSteps = sortedSteps.filter { it.seaTempGrid != null }
    private val airTempSteps = sortedSteps.filter { it.airTempGrid != null }
    private val precipSteps = sortedSteps.filter { it.precipGrid != null }

    private fun headerOf(step: TimeStepGrid): GribHeader = step.gridHeader ?: gridData.header

    open fun getWindVector(lat: Double, lon: Double, timestamp: Long): WindVector? {
        val (lower, upper, ratio) = getTimeSteps(windSteps, timestamp) ?: return null
        val windAtLower = interpolateWind(lat, lon, lower) ?: return null
        val windAtUpper = interpolateWind(lat, lon, upper) ?: return null

        val u = windAtLower.u + ratio * (windAtUpper.u - windAtLower.u)
        val v = windAtLower.v + ratio * (windAtUpper.v - windAtLower.v)
        return WindVector(u, v)
    }

    open fun getCurrentVector(lat: Double, lon: Double, timestamp: Long): WindVector? {
        val (lower, upper, ratio) = getTimeSteps(currentSteps, timestamp) ?: return null
        val curAtLower = interpolateCurrent(lat, lon, lower) ?: return null
        val curAtUpper = interpolateCurrent(lat, lon, upper) ?: return null

        val u = curAtLower.u + ratio * (curAtUpper.u - curAtLower.u)
        val v = curAtLower.v + ratio * (curAtUpper.v - curAtLower.v)
        return WindVector(u, v)
    }

    open fun getPressure(lat: Double, lon: Double, timestamp: Long): Double? {
        val (lower, upper, ratio) = getTimeSteps(pressureSteps, timestamp) ?: return null
        val pAtLower = interpolateScalar(lat, lon, lower.pressureGrid, headerOf(lower)) ?: return null
        val pAtUpper = interpolateScalar(lat, lon, upper.pressureGrid, headerOf(upper)) ?: return null
        return pAtLower + ratio * (pAtUpper - pAtLower)
    }

    open fun getWaveData(lat: Double, lon: Double, timestamp: Long): WaveVector? {
        val (lower, upper, ratio) = getTimeSteps(waveSteps, timestamp) ?: return null
        val hAtLower = interpolateScalar(lat, lon, lower.waveHeightGrid, headerOf(lower)) ?: return null
        val dAtLower = interpolateAngle(lat, lon, lower.waveDirectionGrid, headerOf(lower)) ?: return null
        val hAtUpper = interpolateScalar(lat, lon, upper.waveHeightGrid, headerOf(upper)) ?: return null
        val dAtUpper = interpolateAngle(lat, lon, upper.waveDirectionGrid, headerOf(upper)) ?: return null

        val h = hAtLower + ratio * (hAtUpper - hAtLower)
        val d = interpolateShortestArc(dAtLower, dAtUpper, ratio)

        return WaveVector(h, d)
    }

    /**
     * EB1-13 (approved): height-only wave query. Files without a direction
     * field still carry significant wave height; this interpolates the
     * height over the steps that have it, independent of direction.
     * getWaveData keeps its both-fields contract (the arrow rendering).
     */
    open fun getWaveHeight(lat: Double, lon: Double, timestamp: Long): Double? {
        val (lower, upper, ratio) = getTimeSteps(waveHeightSteps, timestamp) ?: return null
        val hAtLower = interpolateScalar(lat, lon, lower.waveHeightGrid, headerOf(lower)) ?: return null
        val hAtUpper = interpolateScalar(lat, lon, upper.waveHeightGrid, headerOf(upper)) ?: return null
        return hAtLower + ratio * (hAtUpper - hAtLower)
    }

    /**
     * E63: the mean wave period (10-0-15, seconds). Independent of the
     * height/direction family: a file with period but no direction (or vice
     * versa) still serves this query.
     */
    open fun getWavePeriod(lat: Double, lon: Double, timestamp: Long): Double? {
        val (lower, upper, ratio) = getTimeSteps(wavePeriodSteps, timestamp) ?: return null
        val pAtLower = interpolateScalar(lat, lon, lower.wavePeriodGrid, headerOf(lower)) ?: return null
        val pAtUpper = interpolateScalar(lat, lon, upper.wavePeriodGrid, headerOf(upper)) ?: return null
        return pAtLower + ratio * (pAtUpper - pAtLower)
    }

    /** E63: sea temperature (10-3-0, kelvin raw; the display layer converts). */
    open fun getSeaTemp(lat: Double, lon: Double, timestamp: Long): Double? {
        val (lower, upper, ratio) = getTimeSteps(seaTempSteps, timestamp) ?: return null
        val tAtLower = interpolateScalar(lat, lon, lower.seaTempGrid, headerOf(lower)) ?: return null
        val tAtUpper = interpolateScalar(lat, lon, upper.seaTempGrid, headerOf(upper)) ?: return null
        return tAtLower + ratio * (tAtUpper - tAtLower)
    }

    /** E63: 2 m air temperature (0-0-0 @ level 103, kelvin raw). */
    open fun getAirTemp(lat: Double, lon: Double, timestamp: Long): Double? {
        val (lower, upper, ratio) = getTimeSteps(airTempSteps, timestamp) ?: return null
        val tAtLower = interpolateScalar(lat, lon, lower.airTempGrid, headerOf(lower)) ?: return null
        val tAtUpper = interpolateScalar(lat, lon, upper.airTempGrid, headerOf(upper)) ?: return null
        return tAtLower + ratio * (tAtUpper - tAtLower)
    }

    /** E63: precipitation rate (0-1-7, kg m-2 s-1 raw; mm/h at display). */
    open fun getPrecipRate(lat: Double, lon: Double, timestamp: Long): Double? {
        val (lower, upper, ratio) = getTimeSteps(precipSteps, timestamp) ?: return null
        val rAtLower = interpolateScalar(lat, lon, lower.precipGrid, headerOf(lower)) ?: return null
        val rAtUpper = interpolateScalar(lat, lon, upper.precipGrid, headerOf(upper)) ?: return null
        return rAtLower + ratio * (rAtUpper - rAtLower)
    }

    fun interpolateShortestArc(aDeg: Double, bDeg: Double, ratio: Double): Double {
        var diff = (bDeg - aDeg) % 360.0
        if (diff > 180.0) diff -= 360.0
        if (diff < -180.0) diff += 360.0
        val result = aDeg + ratio * diff
        return (result % 360.0 + 360.0) % 360.0
    }

    private fun getTimeSteps(steps: List<TimeStepGrid>, timestamp: Long): Triple<TimeStepGrid, TimeStepGrid, Double>? {
        if (steps.isEmpty()) return null

        if (timestamp <= steps.first().timestamp) return Triple(steps.first(), steps.first(), 0.0)
        if (timestamp >= steps.last().timestamp) return Triple(steps.last(), steps.last(), 0.0)

        // Binary search for efficiency
        val index = steps.binarySearch { it.timestamp.compareTo(timestamp) }

        val lowerIdx: Int
        val upperIdx: Int

        if (index >= 0) {
            lowerIdx = index
            upperIdx = index
        } else {
            upperIdx = -(index + 1)
            lowerIdx = upperIdx - 1
        }

        val lower = steps[lowerIdx]
        val upper = steps[upperIdx]

        val stepSpan = upper.timestamp - lower.timestamp
        val ratio = if (stepSpan > 0) (timestamp - lower.timestamp).toDouble() / stepSpan.toDouble() else 0.0
        return Triple(lower, upper, ratio.coerceIn(0.0, 1.0))
    }

    private fun interpolateAngle(lat: Double, lon: Double, grid: FloatArray?, header: GribHeader): Double? {
        if (grid == null) return null

        var nLon = lon
        while (nLon < header.lonMin) nLon += 360.0
        while (nLon >= header.lonMin + 360.0) nLon -= 360.0

        if (lat < header.latMin || lat > header.latMax) return null

        val latSpan = header.latMax - header.latMin
        val lonSpan = header.lonMax - header.lonMin
        val isGlobalLon = abs(lonSpan - 360.0) < 1.0 || (lonSpan >= 360.0 - (360.0 / header.lonSteps))

        if (!isGlobalLon && (nLon < header.lonMin || nLon > header.lonMax)) return null

        val latFrac = (lat - header.latMin) / latSpan * (header.latSteps - 1)
        val lonFrac = (nLon - header.lonMin) / lonSpan * (header.lonSteps - 1)

        val latIdx = latFrac.toInt().coerceIn(0, header.latSteps - 2)
        val lonIdx = lonFrac.toInt().coerceIn(0, header.lonSteps - 1)
        val nextLonIdx = if (lonIdx + 1 < header.lonSteps) lonIdx + 1 else if (isGlobalLon) 0 else return null

        val latRem = latFrac - latIdx
        val lonRem = lonFrac - lonIdx

        val a00 = grid[latIdx * header.lonSteps + lonIdx].toDouble()
        val a10 = grid[(latIdx + 1) * header.lonSteps + lonIdx].toDouble()
        val a01 = grid[latIdx * header.lonSteps + nextLonIdx].toDouble()
        val a11 = grid[(latIdx + 1) * header.lonSteps + nextLonIdx].toDouble()

        if (a00.isNaN() || a10.isNaN() || a01.isNaN() || a11.isNaN()) return null

        // Convert angles to components for safe interpolation
        val x00 = cos(Math.toRadians(a00))
        val y00 = sin(Math.toRadians(a00))
        val x10 = cos(Math.toRadians(a10))
        val y10 = sin(Math.toRadians(a10))
        val x01 = cos(Math.toRadians(a01))
        val y01 = sin(Math.toRadians(a01))
        val x11 = cos(Math.toRadians(a11))
        val y11 = sin(Math.toRadians(a11))

        val x = x00 * (1 - latRem) * (1 - lonRem) +
                x10 * latRem * (1 - lonRem) +
                x01 * (1 - latRem) * lonRem +
                x11 * latRem * lonRem

        val y = y00 * (1 - latRem) * (1 - lonRem) +
                y10 * latRem * (1 - lonRem) +
                y01 * (1 - latRem) * lonRem +
                y11 * latRem * lonRem

        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun interpolateScalar(lat: Double, lon: Double, grid: FloatArray?, header: GribHeader): Double? {
        if (grid == null) return null

        // Normalize lon to [lonMin, lonMin + 360]
        var nLon = lon
        while (nLon < header.lonMin) nLon += 360.0
        while (nLon >= header.lonMin + 360.0) nLon -= 360.0

        // Check lat bounds
        if (lat < header.latMin || lat > header.latMax) return null

        val latSpan = header.latMax - header.latMin
        val lonSpan = header.lonMax - header.lonMin

        // Handle global grid vs regional
        val isGlobalLon = abs(lonSpan - 360.0) < 1.0 || (lonSpan >= 360.0 - (360.0 / header.lonSteps))

        if (!isGlobalLon && (nLon < header.lonMin || nLon > header.lonMax)) return null

        val latFrac = (lat - header.latMin) / latSpan * (header.latSteps - 1)
        val lonFrac = (nLon - header.lonMin) / lonSpan * (header.lonSteps - 1)

        val latIdx = latFrac.toInt().coerceIn(0, header.latSteps - 2)
        val lonIdx = lonFrac.toInt().coerceIn(0, header.lonSteps - 1)

        val nextLonIdx = if (lonIdx + 1 < header.lonSteps) lonIdx + 1 else if (isGlobalLon) 0 else return null

        val latRem = latFrac - latIdx
        val lonRem = lonFrac - lonIdx

        val v00 = grid[latIdx * header.lonSteps + lonIdx].toDouble()
        val v10 = grid[(latIdx + 1) * header.lonSteps + lonIdx].toDouble()
        val v01 = grid[latIdx * header.lonSteps + nextLonIdx].toDouble()
        val v11 = grid[(latIdx + 1) * header.lonSteps + nextLonIdx].toDouble()

        if (v00.isNaN() || v10.isNaN() || v01.isNaN() || v11.isNaN()) return null

        return v00 * (1 - latRem) * (1 - lonRem) +
                v10 * latRem * (1 - lonRem) +
                v01 * (1 - latRem) * lonRem +
                v11 * latRem * lonRem
    }

    private fun interpolateWind(lat: Double, lon: Double, timeStep: TimeStepGrid): WindVector? {
        val header = headerOf(timeStep)
        val u = interpolateScalar(lat, lon, timeStep.uGrid, header) ?: return null
        val v = interpolateScalar(lat, lon, timeStep.vGrid, header) ?: return null
        return WindVector(u, v)
    }

    private fun interpolateCurrent(lat: Double, lon: Double, timeStep: TimeStepGrid): WindVector? {
        val header = headerOf(timeStep)
        val u = interpolateScalar(lat, lon, timeStep.currentUGrid, header) ?: return null
        val v = interpolateScalar(lat, lon, timeStep.currentVGrid, header) ?: return null
        return WindVector(u, v)
    }

    private fun abs(d: Double): Double = if (d < 0) -d else d
}
