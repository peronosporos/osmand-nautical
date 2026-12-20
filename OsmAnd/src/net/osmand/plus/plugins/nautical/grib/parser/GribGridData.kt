package net.osmand.plus.plugins.nautical.grib.parser

data class GribHeader(
    val latMin: Double,
    val latMax: Double,
    val lonMin: Double,
    val lonMax: Double,
    val latSteps: Int,
    val lonSteps: Int
)

data class WindVector(
    val u: Double, // eastward wind (m/s)
    val v: Double  // northward wind (m/s)
) {
    val speed: Double
        get() = kotlin.math.sqrt(u * u + v * v)

    val direction: Double
        get() = (kotlin.math.atan2(-u, -v) * 180.0 / Math.PI + 360.0) % 360.0
}

data class WaveVector(
    val height: Double,    // Significant wave height (m)
    val direction: Double  // Mean wave direction (degrees)
)

data class TimeStepGrid(
    val timestamp: Long,
    val uGrid: FloatArray? = null,
    val vGrid: FloatArray? = null,
    val pressureGrid: FloatArray? = null,    // Surface pressure (hPa)
    val waveHeightGrid: FloatArray? = null,  // Significant wave height (m)
    val waveDirectionGrid: FloatArray? = null, // Wave direction (degrees)
    val currentUGrid: FloatArray? = null,   // Eastward current (m/s)
    val currentVGrid: FloatArray? = null,    // Northward current (m/s)
    // Grid geometry this step's arrays were decoded on. Weather files can mix
    // grids per parameter (e.g. wind 0.25 deg, waves 0.5 deg in one file), so
    // each step carries the geometry of the grid that produced its data.
    val gridHeader: GribHeader? = null,
    // E63: the four new parameter grids, appended AFTER gridHeader with
    // defaults so every existing positional construction (including the
    // read-only test tree) keeps compiling. Raw units: wave period in
    // seconds, sea temperature in kelvin, air temperature in kelvin,
    // precipitation rate in kg m-2 s-1 (display layers convert).
    val wavePeriodGrid: FloatArray? = null,
    val seaTempGrid: FloatArray? = null,
    val airTempGrid: FloatArray? = null,
    val precipGrid: FloatArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as TimeStepGrid

        if (timestamp != other.timestamp) return false
        if (uGrid != null) {
            if (other.uGrid == null) return false
            if (!uGrid.contentEquals(other.uGrid)) return false
        } else if (other.uGrid != null) return false
        if (vGrid != null) {
            if (other.vGrid == null) return false
            if (!vGrid.contentEquals(other.vGrid)) return false
        } else if (other.vGrid != null) return false
        if (pressureGrid != null) {
            if (other.pressureGrid == null) return false
            if (!pressureGrid.contentEquals(other.pressureGrid)) return false
        } else if (other.pressureGrid != null) return false
        
        if (waveHeightGrid != null) {
            if (other.waveHeightGrid == null) return false
            if (!waveHeightGrid.contentEquals(other.waveHeightGrid)) return false
        } else if (other.waveHeightGrid != null) return false

        if (waveDirectionGrid != null) {
            if (other.waveDirectionGrid == null) return false
            if (!waveDirectionGrid.contentEquals(other.waveDirectionGrid)) return false
        } else if (other.waveDirectionGrid != null) return false

        if (currentUGrid != null) {
            if (other.currentUGrid == null) return false
            if (!currentUGrid.contentEquals(other.currentUGrid)) return false
        } else if (other.currentUGrid != null) return false

        if (currentVGrid != null) {
            if (other.currentVGrid == null) return false
            if (!currentVGrid.contentEquals(other.currentVGrid)) return false
        } else if (other.currentVGrid != null) return false

        if (gridHeader != other.gridHeader) return false

        if (wavePeriodGrid != null) {
            if (other.wavePeriodGrid == null) return false
            if (!wavePeriodGrid.contentEquals(other.wavePeriodGrid)) return false
        } else if (other.wavePeriodGrid != null) return false
        if (seaTempGrid != null) {
            if (other.seaTempGrid == null) return false
            if (!seaTempGrid.contentEquals(other.seaTempGrid)) return false
        } else if (other.seaTempGrid != null) return false
        if (airTempGrid != null) {
            if (other.airTempGrid == null) return false
            if (!airTempGrid.contentEquals(other.airTempGrid)) return false
        } else if (other.airTempGrid != null) return false
        if (precipGrid != null) {
            if (other.precipGrid == null) return false
            if (!precipGrid.contentEquals(other.precipGrid)) return false
        } else if (other.precipGrid != null) return false

        return true
    }

    override fun hashCode(): Int {
        var result = timestamp.hashCode()
        result = 31 * result + (uGrid?.contentHashCode() ?: 0)
        result = 31 * result + (vGrid?.contentHashCode() ?: 0)
        result = 31 * result + (pressureGrid?.contentHashCode() ?: 0)
        result = 31 * result + (waveHeightGrid?.contentHashCode() ?: 0)
        result = 31 * result + (waveDirectionGrid?.contentHashCode() ?: 0)
        result = 31 * result + (currentUGrid?.contentHashCode() ?: 0)
        result = 31 * result + (currentVGrid?.contentHashCode() ?: 0)
        result = 31 * result + (gridHeader?.hashCode() ?: 0)
        result = 31 * result + (wavePeriodGrid?.contentHashCode() ?: 0)
        result = 31 * result + (seaTempGrid?.contentHashCode() ?: 0)
        result = 31 * result + (airTempGrid?.contentHashCode() ?: 0)
        result = 31 * result + (precipGrid?.contentHashCode() ?: 0)
        return result
    }
}

data class GribGridData(
    val header: GribHeader,
    val timeSteps: List<TimeStepGrid>,
    var fileName: String? = null
)
