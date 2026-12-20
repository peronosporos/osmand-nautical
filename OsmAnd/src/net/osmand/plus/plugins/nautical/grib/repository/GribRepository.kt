package net.osmand.plus.plugins.nautical.grib.repository

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import net.osmand.PlatformUtil
import net.osmand.plus.plugins.nautical.grib.parser.GribGridData
import net.osmand.plus.plugins.nautical.grib.parser.GribImportReport
import net.osmand.plus.plugins.nautical.grib.parser.GribInterpolationEngine
import net.osmand.plus.plugins.nautical.grib.parser.GribPagedEngine
import net.osmand.plus.plugins.nautical.grib.parser.GribPagedStore
import net.osmand.plus.plugins.nautical.grib.parser.GribParseOutcome
import net.osmand.plus.plugins.nautical.grib.parser.WaveVector
import net.osmand.plus.plugins.nautical.grib.parser.WindVector
import java.io.InputStream
import java.util.Collections

enum class GribStatus {
    IDLE,
    LOADING,
    READY,
    ERROR,
    UNSUPPORTED_EDITION,
    /**
     * EB1-01 (E43b, approved design C): the file's largest single forecast
     * timestep would exceed the decode budget even under timestep paging,
     * so the import is refused with the concrete numbers surfaced.
     */
    TOO_LARGE
}

class GribRepository {
    private val log = PlatformUtil.getLog(GribRepository::class.java)
    
    companion object {
        const val GRIB_DIR = "nautical/grib"

        /**
         * EB1-04 (E43c, approved pick "wire it"): custom-prop key of the
         * query-throttle toggle ("true"/"false", default "false"). Persisted
         * through the custom-render-property channel because registered
         * preferences live in the read-only OsmandSettings; the GRIB manager
         * sheet exposes a programmatic switch bound to it, and the
         * dependency container wires the live value into [isThrottled].
         */
        const val GRIB_THROTTLE_PROP = "nauticalGribThrottleQueries"

        /**
         * E63: custom-prop key of the conditions-labels toggle ("true"/"false",
         * default "true") - whether the GRIB overlay draws the sparse sea/air
         * temperature and precipitation labels. Persisted through the same
         * channel as the throttle toggle; the GRIB manager sheet exposes a
         * programmatic switch bound to it.
         */
        const val GRIB_CONDITIONS_PROP = "nauticalGribShowConditions"

        /**
         * E64: custom-prop key of the sea-temperature heatmap toggle
         * ("true"/"false", default "false" - opt-in: the surface paints
         * over the base map). The GRIB manager sheet exposes a switch
         * bound to it, like the conditions toggle above.
         */
        const val SST_HEATMAP_PROP = "nauticalGribSstHeatmap"

        /**
         * E69: custom-prop key of the wind-speed heatmap toggle
         * ("true"/"false", default "false" - opt-in, like the SST
         * surface above). The GRIB manager sheet exposes a switch
         * bound to it, after the sea-temperature switch.
         */
        const val WIND_HEATMAP_PROP = "nauticalGribWindHeatmap"

        /**
         * EB1-01 (E43b, design C): hard ceiling on ONE forecast timestep's
         * decoded footprint. Timestep paging keeps steady-state residency at
         * MAX_DECODED_STEPS timesteps, but a single pathological timestep
         * (e.g. an ultra-high-resolution grid) cannot be paged under, so the
         * import is refused above this budget instead of OOM-ing the app.
         */
        const val MAX_STEP_FOOTPRINT_BYTES: Long = 96L * 1024L * 1024L
    }
    
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        log.error("GribRepository Scope Error: ${throwable.message}", throwable)
    }
    
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)

    var isThrottled: Boolean = false
        set(value) {
            field = value
            if (value) {
                lastThrottledValueMap.clear()
            }
        }

    private val lastThrottledValueMap: MutableMap<Long, Any> = Collections.synchronizedMap(
        object : LinkedHashMap<Long, Any>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Any>?): Boolean {
                return size > 512
            }
        }
    )

    private val _status = MutableStateFlow(GribStatus.IDLE)
    val status: StateFlow<GribStatus> = _status.asStateFlow()

    // EB1-02/EB1-12 (E43a): diagnostics of the LAST load attempt, cleared at
    // the start of each attempt and on cleanup. The manager sheet surfaces
    // summaryLine() on READY and skipDetail() on ERROR so a half-read file
    // explains itself instead of producing silent empty layers.
    private val _importReport = MutableStateFlow<GribImportReport?>(null)
    val importReport: StateFlow<GribImportReport?> = _importReport.asStateFlow()

    /**
     * res wave 3 (EB1-12 determinate progress): the scan/parse fraction 0..1
     * while LOADING; negative means "not measurable yet" and the sheet keeps
     * the bar indeterminate. Coarsened to whole percent on the writer side so
     * the flow does not flood per message.
     */
    private val _parseProgress = MutableStateFlow(-1f)
    val parseProgress: StateFlow<Float> = _parseProgress.asStateFlow()

    private var interpolationEngine: GribInterpolationEngine? = null
    val engine: GribInterpolationEngine?
        get() = interpolationEngine
    var gridData: GribGridData? = null
        private set

    /**
     * EB1-01 (E43b): under the paged path (edition 2) this is the raw-bytes +
     * index store backing the engine; gridData holds metadata-only
     * placeholder steps (timestamps + headers) so timestamp consumers keep
     * working while the decoded grids live only in the store's LRU.
     */
    private var pagedStore: GribPagedStore? = null

    /**
     * EB1-01 (E43b): wave-data presence for surfaces that previously read
     * gridData's arrays (NauticalSailingSettings) - under paging the arrays
     * are placeholders, so presence is tracked at load time from the index
     * (edition 2) or the decoded data (edition 1 fallback).
     */
    var hasWaveData: Boolean = false
        private set

    private var parsingJob: kotlinx.coroutines.Job? = null

    fun cleanup() {
        parsingJob?.cancel()
        interpolationEngine = null
        pagedStore = null
        gridData = null
        hasWaveData = false
        _status.value = GribStatus.IDLE
        _importReport.value = null
        lastThrottledValueMap.clear()
        log.info("GRIB repository state cleared.")
    }

    fun loadGrib(bytes: ByteArray) {
        parsingJob?.cancel()
        _status.value = GribStatus.LOADING
        _importReport.value = null
        _parseProgress.value = -1f
        
        parsingJob = scope.launch {
            try {
                // Robust edition detection: find "GRIB" magic
                var offset = -1
                for (i in 0 until bytes.size - 8) {
                    if (bytes[i] == 'G'.code.toByte() && bytes[i+1] == 'R'.code.toByte() && 
                        bytes[i+2] == 'I'.code.toByte() && bytes[i+3] == 'B'.code.toByte()) {
                        offset = i
                        break
                    }
                }

                if (offset == -1) {
                    _status.value = GribStatus.ERROR
                    log.error("GRIB: Magic marker not found")
                    return@launch
                }
                
                val edition = bytes[offset + 7].toInt()
                if (edition == 2) {
                    // EB1-01 (E43b, approved design C): index the file without
                    // decoding, enforce the single-timestep cap, then serve
                    // queries through the paged store. gridData holds the
                    // metadata-only placeholders (timestamps + headers).
                    val parser = net.osmand.plus.plugins.nautical.grib.parser.GribParser()
                    var lastPct = -1
                    val index = parser.buildIndex(bytes) { fraction ->
                        val pct = (fraction.coerceIn(0f, 1f) * 100f).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            _parseProgress.value = pct / 100f
                        }
                    }
                    _importReport.value = index.report
                    if (index.report.largestStepFootprintBytes > MAX_STEP_FOOTPRINT_BYTES) {
                        gridData = null
                        interpolationEngine = null
                        pagedStore = null
                        hasWaveData = false
                        _status.value = GribStatus.TOO_LARGE
                        log.error("GRIB refused: largest timestep ${index.report.largestStepFootprintBytes} bytes exceeds the $MAX_STEP_FOOTPRINT_BYTES budget")
                        return@launch
                    }
                    val header = index.header
                    if (header == null || index.groups.isEmpty()) {
                        gridData = null
                        interpolationEngine = null
                        pagedStore = null
                        hasWaveData = false
                        _status.value = GribStatus.ERROR
                        log.error("Failed to parse GRIB file (no decodable grid)")
                        return@launch
                    }
                    val metadata = GribGridData(header, index.placeholderSteps())
                    val store = GribPagedStore(parser, index)
                    val engine = GribPagedEngine(metadata, store)
                    this@GribRepository.gridData = metadata
                    interpolationEngine = engine
                    pagedStore = store
                    // EB1-13 (approved): height-only files (no direction
                    // field) count as wave data too; waveHeightTimestamps is
                    // a superset of waveTimestamps.
                    hasWaveData = index.waveHeightTimestamps.isNotEmpty()
                    lastThrottledValueMap.clear()
                    _status.value = GribStatus.READY
                    log.debug("GRIB v2 loaded through the paged store (${index.entries.size} indexed fields, ${index.allTimestamps.size} timesteps)")
                } else if (edition == 1) {
                    // GRIB1 stays on the eager path (legacy files are small
                    // regional sets; the EB1-01 heap bomb is global GRIB2).
                    var lastPct1 = -1
                    val outcome = net.osmand.plus.plugins.nautical.grib.parser.Grib1Parser().parseWithReport(bytes) { fraction ->
                        val pct = (fraction.coerceIn(0f, 1f) * 100f).toInt()
                        if (pct != lastPct1) {
                            lastPct1 = pct
                            _parseProgress.value = pct / 100f
                        }
                    }
                    _importReport.value = outcome.report
                    val data = outcome.data
                    pagedStore = null
                    if (data != null) {
                        this@GribRepository.gridData = data
                        interpolationEngine = GribInterpolationEngine(data)
                        hasWaveData = data.timeSteps.any { it.waveHeightGrid != null }
                        lastThrottledValueMap.clear()
                        _status.value = GribStatus.READY
                        log.debug("GRIB v1 successfully loaded and parsed (eager path)")
                    } else {
                        gridData = null
                        interpolationEngine = null
                        hasWaveData = false
                        _status.value = GribStatus.ERROR
                        log.error("Failed to parse GRIB file")
                    }
                } else {
                    gridData = null
                    interpolationEngine = null
                    hasWaveData = false
                    _status.value = GribStatus.ERROR
                    log.error("Failed to parse GRIB file")
                }
            } catch (e: net.osmand.plus.plugins.nautical.grib.parser.UnsupportedGribException) {
                _status.value = GribStatus.UNSUPPORTED_EDITION
                log.error("Unsupported GRIB: ${e.message}")
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    _status.value = GribStatus.ERROR
                    log.error("Error loading GRIB: ${e.message}")
                }
            }
        }
    }

    fun fetchFromSignalK(restService: net.osmand.plus.plugins.nautical.network.SignalKRestService, pluginId: String) {
        _status.value = GribStatus.LOADING
        scope.launch(Dispatchers.IO) {
            try {
                val response = restService.getGribData(pluginId)
                if (response.isSuccessful) {
                    val body = response.body()
                    if (body != null) {
                        loadGrib(body.bytes())
                    } else {
                        _status.value = GribStatus.ERROR
                    }
                } else {
                    _status.value = GribStatus.ERROR
                }
            } catch (e: Exception) {
                log.error("Failed to fetch GRIB from Signal K: ${e.message}")
                _status.value = GribStatus.ERROR
            }
        }
    }

    private fun getSpatialKey(lat: Double, lon: Double, timestamp: Long, prefix: Int): Long {
        // Spatial hashing: 0.01 degree precision (~1km)
        val latKey = (lat * 100).toLong()
        val lonKey = (lon * 100).toLong()
        val timeKey = timestamp / 600000 // 10 min
        
        // Combine into 64-bit Long: [4 bits prefix][20 bits time][20 bits lat][20 bits lon]
        return (prefix.toLong() and 0xF shl 60) or
               ((timeKey and 0xFFFFF) shl 40) or
               ((latKey + 9000 and 0xFFFFF) shl 20) or
               ((lonKey + 18000 and 0xFFFFF))
    }

    fun getWindVector(lat: Double, lon: Double, timestamp: Long): WindVector? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 1)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? WindVector }
                val vector = interpolationEngine?.getWindVector(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = vector
                return vector
            }
        }
        return interpolationEngine?.getWindVector(lat, lon, timestamp)
    }

    fun getCurrentVector(lat: Double, lon: Double, timestamp: Long): WindVector? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 2)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? WindVector }
                val vector = interpolationEngine?.getCurrentVector(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = vector
                return vector
            }
        }
        return interpolationEngine?.getCurrentVector(lat, lon, timestamp)
    }

    fun getPressure(lat: Double, lon: Double, timestamp: Long): Double? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 3)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? Double }
                val value = interpolationEngine?.getPressure(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = value
                return value
            }
        }
        return interpolationEngine?.getPressure(lat, lon, timestamp)
    }

    fun getWaveData(lat: Double, lon: Double, timestamp: Long): WaveVector? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 4)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? WaveVector }
                val data = interpolationEngine?.getWaveData(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = data
                return data
            }
        }
        return interpolationEngine?.getWaveData(lat, lon, timestamp)
    }

    /** EB1-13 (approved): height-only query for files without a direction field. */
    fun getWaveHeight(lat: Double, lon: Double, timestamp: Long): Double? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 5)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? Double }
                val height = interpolationEngine?.getWaveHeight(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = height
                return height
            }
        }
        return interpolationEngine?.getWaveHeight(lat, lon, timestamp)
    }

    // E63: the four new parameter queries (10-0-15 s; 10-3-0 K;
    // 0-0-0@103 K; 0-1-7 kg m-2 s-1 - raw units, display converts),
    // throttled like the legacy ones with their own spatial-key prefixes.
    fun getWavePeriod(lat: Double, lon: Double, timestamp: Long): Double? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 6)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? Double }
                val period = interpolationEngine?.getWavePeriod(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = period
                return period
            }
        }
        return interpolationEngine?.getWavePeriod(lat, lon, timestamp)
    }

    fun getSeaTemp(lat: Double, lon: Double, timestamp: Long): Double? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 7)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? Double }
                val temp = interpolationEngine?.getSeaTemp(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = temp
                return temp
            }
        }
        return interpolationEngine?.getSeaTemp(lat, lon, timestamp)
    }

    fun getAirTemp(lat: Double, lon: Double, timestamp: Long): Double? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 8)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? Double }
                val temp = interpolationEngine?.getAirTemp(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = temp
                return temp
            }
        }
        return interpolationEngine?.getAirTemp(lat, lon, timestamp)
    }

    fun getPrecipRate(lat: Double, lon: Double, timestamp: Long): Double? {
        if (isThrottled) {
            val key = getSpatialKey(lat, lon, timestamp, 9)
            synchronized(lastThrottledValueMap) {
                lastThrottledValueMap[key]?.let { return it as? Double }
                val rate = interpolationEngine?.getPrecipRate(lat, lon, timestamp) ?: return null
                lastThrottledValueMap[key] = rate
                return rate
            }
        }
        return interpolationEngine?.getPrecipRate(lat, lon, timestamp)
    }
}
