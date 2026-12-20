package net.osmand.plus.plugins.nautical.grib.parser

/**
 * EB1-01 (E43b, approved design C): a timestep-paged GRIB2 store. Instead of
 * holding the whole decoded grid set in RAM (a 0.25 deg global marine set at
 * 40 steps is ~1.16 GB decoded), the store keeps the raw file bytes plus the
 * parsed [GribFileIndex] and decodes individual forecast timesteps on demand
 * through an LRU of [MAX_DECODED_STEPS] decoded timesteps. Scrubbing a long
 * forecast evicts old steps instead of growing the heap.
 */
class GribPagedStore(
    private val parser: GribParser,
    val index: GribFileIndex
) {

    private val lock = Any()

    // Access-ordered LRU: the most recently decoded timesteps stay resident,
    // the eldest is evicted when the cap is exceeded.
    private val decodedSteps = object : LinkedHashMap<Long, List<TimeStepGrid>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<TimeStepGrid>>?): Boolean {
            return size > MAX_DECODED_STEPS
        }
    }

    /** Decodes (or returns the cached) timestep grid groups for one timestamp. */
    fun stepsAt(timestamp: Long): List<TimeStepGrid> = synchronized(lock) {
        decodedSteps.getOrPut(timestamp) { parser.decodeStepGroups(index, timestamp) }
    }

    companion object {
        const val MAX_DECODED_STEPS = 3
    }
}

/**
 * The query surface of the paged store (EB1-01): a subclass of
 * [GribInterpolationEngine], so every consumer typed against the eager engine
 * (the isochrone routing engine, the oceanographic layer, the repository)
 * works unchanged. The four query methods are overridden to delegate to a
 * small eager engine built over ONLY the 1-2 timesteps adjacent to the
 * query (per parameter family, mirroring the eager engine's step filters),
 * which is exactly the data the eager math would have used - so query
 * results are equivalent while residency stays bounded by the store's LRU.
 */
class GribPagedEngine(
    /** Metadata-only grid data (placeholder steps) - the base class filters find nothing there; all queries are overridden. */
    metadata: GribGridData,
    private val store: GribPagedStore
) : GribInterpolationEngine(metadata) {

    private data class EngineKey(val family: Int, val lo: Long, val hi: Long)

    // One small eager engine per (family, timestamp pair); the cap covers all
    // four families without re-decoding on interleaved queries. The decoded
    // steps themselves live in the store's LRU; the engines only reference them.
    private val engineCache = object : LinkedHashMap<EngineKey, GribInterpolationEngine>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EngineKey, GribInterpolationEngine>?): Boolean {
            return size > MAX_CACHED_ENGINES
        }
    }

    private fun engineFor(family: Int, familyTimestamps: List<Long>, timestamp: Long): GribInterpolationEngine? {
        if (familyTimestamps.isEmpty()) return null
        val header = store.index.header ?: return null
        val (lo, hi) = bracket(familyTimestamps, timestamp)
        val key = EngineKey(family, lo, hi)
        synchronized(this) {
            engineCache[key]?.let { return it }
        }
        val steps = store.stepsAt(lo) + store.stepsAt(hi)
        val engine = GribInterpolationEngine(GribGridData(header, steps))
        synchronized(this) {
            engineCache[key] = engine
        }
        return engine
    }

    /** Mirrors the eager engine's clamp-and-bracket semantics. */
    private fun bracket(timestamps: List<Long>, t: Long): Pair<Long, Long> {
        if (t <= timestamps.first()) return timestamps.first() to timestamps.first()
        if (t >= timestamps.last()) return timestamps.last() to timestamps.last()
        val idx = timestamps.binarySearch(t)
        val hi = if (idx >= 0) idx else -(idx + 1)
        val lo = if (idx >= 0) idx else hi - 1
        return timestamps[lo] to timestamps[hi]
    }

    override fun getWindVector(lat: Double, lon: Double, timestamp: Long): WindVector? {
        return engineFor(FAMILY_WIND, store.index.windTimestamps, timestamp)?.getWindVector(lat, lon, timestamp)
    }

    override fun getCurrentVector(lat: Double, lon: Double, timestamp: Long): WindVector? {
        return engineFor(FAMILY_CURRENT, store.index.currentTimestamps, timestamp)?.getCurrentVector(lat, lon, timestamp)
    }

    override fun getPressure(lat: Double, lon: Double, timestamp: Long): Double? {
        return engineFor(FAMILY_PRESSURE, store.index.pressureTimestamps, timestamp)?.getPressure(lat, lon, timestamp)
    }

    override fun getWaveData(lat: Double, lon: Double, timestamp: Long): WaveVector? {
        return engineFor(FAMILY_WAVE, store.index.waveTimestamps, timestamp)?.getWaveData(lat, lon, timestamp)
    }

    // EB1-13 (approved): height-only queries pair steps from the height
    // presence list; the same cached eager engine serves both wave queries.
    override fun getWaveHeight(lat: Double, lon: Double, timestamp: Long): Double? {
        return engineFor(FAMILY_WAVE, store.index.waveHeightTimestamps, timestamp)?.getWaveHeight(lat, lon, timestamp)
    }

    // E63: the four new parameter families, each with its OWN presence list
    // (a distinct family id per list, so an engine cached for one list can
    // never serve another's bracket).
    override fun getWavePeriod(lat: Double, lon: Double, timestamp: Long): Double? {
        return engineFor(FAMILY_WAVE_PERIOD, store.index.wavePeriodTimestamps, timestamp)?.getWavePeriod(lat, lon, timestamp)
    }

    override fun getSeaTemp(lat: Double, lon: Double, timestamp: Long): Double? {
        return engineFor(FAMILY_SEA_TEMP, store.index.seaTempTimestamps, timestamp)?.getSeaTemp(lat, lon, timestamp)
    }

    override fun getAirTemp(lat: Double, lon: Double, timestamp: Long): Double? {
        return engineFor(FAMILY_AIR_TEMP, store.index.airTempTimestamps, timestamp)?.getAirTemp(lat, lon, timestamp)
    }

    override fun getPrecipRate(lat: Double, lon: Double, timestamp: Long): Double? {
        return engineFor(FAMILY_PRECIP, store.index.precipTimestamps, timestamp)?.getPrecipRate(lat, lon, timestamp)
    }

    companion object {
        const val FAMILY_WIND = 0
        const val FAMILY_CURRENT = 1
        const val FAMILY_PRESSURE = 2
        const val FAMILY_WAVE = 3
        // E63 families: one id per presence list.
        const val FAMILY_WAVE_PERIOD = 4
        const val FAMILY_SEA_TEMP = 5
        const val FAMILY_AIR_TEMP = 6
        const val FAMILY_PRECIP = 7
        // E63: the cap now covers all eight families.
        const val MAX_CACHED_ENGINES = 8
    }
}
