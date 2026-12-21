package net.osmand.plus.plugins.nautical.grib.parser

/**
 * Per-message index of a GRIB2 file (EB1-01, E43b implementation of the
 * approved design C): a cheap header walk records every decodable message
 * WITHOUT decoding its data section, so a paged store can decode individual
 * forecast timesteps on demand instead of holding the whole decoded grid
 * set in RAM (a 0.25 deg global marine set at 40 steps is ~1.16 GB decoded).
 *
 * The index doubles as the EB1-02 report builder: every skip category
 * (packing, grid template, level type, timestamp, unknown parameter) and
 * the duplicate-slot classification is visible in the headers, so the
 * report is collected exactly once during this pass and the decode paths
 * never re-collect (which would double-count).
 */
class GribMessageEntry(
    val timestamp: Long,
    val header: GribHeader,
    val discipline: Int,
    val cat: Int,
    val num: Int,
    val levelType: Int,
    /** Data representation template (section 5 octet 10); 0 = simple packing. */
    val packingTemplate: Int,
    val sec5: Int,
    val sec6: Int?,
    val sec7: Int,
    val ni: Int,
    val nj: Int,
    val scanMode: Int,
    /** True when this entry's decoded field feeds a grid slot (false: level-skip, unknown parameter, a duplicate-slot shadow, or an unsupported product-definition template). */
    val merges: Boolean,
    /** The slot the entry feeds when [merges] is true. */
    val slot: GribParamSlot?,
    /**
     * E73: the decode-time value scale applied before the merge (1.0 =
     * raw). Set for the total precipitation (0-1-8) decoded from product
     * template 4.8: the accumulated kg m-2 over the encoded interval
     * converts into the rate (kg m-2 s-1) the slot expects.
     */
    val precipRateScale: Double = 1.0
) {
    val key: String get() = "$discipline-$cat-$num"
    val fieldBytes: Long get() = ni.toLong() * nj.toLong() * 4L
}

/**
 * Canonical parameter slots with the E43a merge semantics as the single
 * classification source: PRESSURE_SURFACE (0-3-0) only fills an empty
 * pressure slot, PRESSURE_MSL (0-3-1) always overwrites; every other known
 * slot overwrites freely. GribParser.simulateSlot and GribParser.mergeSlot
 * below both switch on this enum so the index-time simulation and the
 * decode-time merge cannot drift apart.
 */
enum class GribParamSlot(val parameterName: String) {
    WIND_U("wind u"),
    WIND_V("wind v"),
    PRESSURE_SURFACE("pressure"),
    PRESSURE_MSL("pressure"),
    CURRENT_U("current u"),
    CURRENT_V("current v"),
    WAVE_HEIGHT("wave height"),
    WAVE_DIRECTION("wave direction"),
    // E63: the four approved new parameters. Wave period is 10-0-15 (mean
    // period of combined wind waves and swell, seconds - the same
    // "combined" semantics as the height slot 10-0-3); sea temperature is
    // 10-3-0 (WTMP, kelvin); precipitation rate is 0-1-7 (kg m-2 s-1,
    // displayed as mm/h); air temperature is 0-0-0 at level type 103 only
    // (the 2 m temperature - the same triple at other levels stays UNKNOWN
    // because ground/skin temperature is not air temperature).
    WAVE_PERIOD("wave period"),
    SEA_TEMP("sea temperature"),
    AIR_TEMP("air temperature"),
    PRECIP_RATE("precipitation"),
    UNKNOWN("")
}

fun gribParamSlotOf(discipline: Int, cat: Int, num: Int, levelType: Int = 0): GribParamSlot = when {
    // E63: the new parameters. Air temperature is level-conditional; the
    // other three (and every legacy slot) are level-agnostic, so every
    // existing call - with or without the defaulted level - classifies
    // exactly as before.
    discipline == 0 && cat == 0 && num == 0 && levelType == 103 -> GribParamSlot.AIR_TEMP
    discipline == 0 && cat == 1 && num == 7 -> GribParamSlot.PRECIP_RATE
    discipline == 10 && cat == 0 && num == 15 -> GribParamSlot.WAVE_PERIOD
    discipline == 10 && cat == 3 && num == 0 -> GribParamSlot.SEA_TEMP
    discipline == 0 && cat == 2 && num == 2 -> GribParamSlot.WIND_U
    discipline == 0 && cat == 2 && num == 3 -> GribParamSlot.WIND_V
    discipline == 0 && cat == 3 && num == 0 -> GribParamSlot.PRESSURE_SURFACE
    discipline == 0 && cat == 3 && num == 1 -> GribParamSlot.PRESSURE_MSL
    discipline == 10 && cat == 1 && num == 2 -> GribParamSlot.CURRENT_U
    discipline == 10 && cat == 1 && num == 3 -> GribParamSlot.CURRENT_V
    discipline == 10 && cat == 0 && num == 3 -> GribParamSlot.WAVE_HEIGHT
    discipline == 10 && cat == 0 && num == 4 -> GribParamSlot.WAVE_DIRECTION
    else -> GribParamSlot.UNKNOWN
}

/**
 * The file-level index: global header (the LAST valid grid template seen in
 * file order, mirroring the eager parser's globalHeader), the gated entries
 * in file order, the (timestamp, header) groups in creation order (mirroring
 * the eager stepFor behavior, including groups that received no mapped field),
 * and the per-family timestamp presence lists that mirror the interpolation
 * engine's step filters (wind/current need BOTH components; getWaveData needs
 * height AND direction, while the EB1-13 height-only surface needs height).
 */
class GribFileIndex(
    /** The raw file bytes (EB1-01: the store decodes from them on demand). */
    val bytes: ByteArray,
    val header: GribHeader?,
    val entries: List<GribMessageEntry>,
    val groups: List<Pair<Long, GribHeader>>,
    val report: GribImportReport
) {
    /** Distinct group timestamps in first-seen order (the eager flatten order). */
    val timestampsInOrder: List<Long> = groups.map { it.first }.distinct()

    /** Distinct sorted timestamps carrying at least one group. */
    val allTimestamps: List<Long> = groups.map { it.first }.distinct().sorted()

    private fun familyTimestamps(hasFamily: (Pair<Long, GribHeader>) -> Boolean): List<Long> =
        groups.filter(hasFamily).map { it.first }.distinct().sorted()

    val windTimestamps: List<Long>
    val currentTimestamps: List<Long>
    val pressureTimestamps: List<Long>
    val waveTimestamps: List<Long>

    /** EB1-13 (approved): timestamps carrying wave HEIGHT (with or without direction); a superset of waveTimestamps. */
    val waveHeightTimestamps: List<Long>

    /** E63: per-parameter presence for the four new slots (each interpolates independently, like the height-only surface). */
    val wavePeriodTimestamps: List<Long>
    val seaTempTimestamps: List<Long>
    val airTempTimestamps: List<Long>
    val precipTimestamps: List<Long>

    init {
        // Per-group presence flags merged from the entries in file order,
        // mirroring the eager merge: a slot counts as present when an entry
        // merged into it (NaN-filled arrays from unsupported packing count,
        // exactly as in the eager path where mapParameter received them).
        data class Sim(
            var u: Boolean = false, var v: Boolean = false, var pressure: Boolean = false,
            var cu: Boolean = false, var cv: Boolean = false,
            var wh: Boolean = false, var wd: Boolean = false,
            // E63 presence flags for the four new slots.
            var wp: Boolean = false, var st: Boolean = false,
            var at: Boolean = false, var pr: Boolean = false
        )
        val sims = LinkedHashMap<Pair<Long, GribHeader>, Sim>()
        for (e in entries) {
            if (!e.merges || e.slot == null || e.slot == GribParamSlot.UNKNOWN) continue
            val sim = sims.getOrPut(e.timestamp to e.header) { Sim() }
            when (e.slot) {
                GribParamSlot.WIND_U -> sim.u = true
                GribParamSlot.WIND_V -> sim.v = true
                GribParamSlot.PRESSURE_SURFACE, GribParamSlot.PRESSURE_MSL -> sim.pressure = true
                GribParamSlot.CURRENT_U -> sim.cu = true
                GribParamSlot.CURRENT_V -> sim.cv = true
                GribParamSlot.WAVE_HEIGHT -> sim.wh = true
                GribParamSlot.WAVE_DIRECTION -> sim.wd = true
                GribParamSlot.WAVE_PERIOD -> sim.wp = true
                GribParamSlot.SEA_TEMP -> sim.st = true
                GribParamSlot.AIR_TEMP -> sim.at = true
                GribParamSlot.PRECIP_RATE -> sim.pr = true
                GribParamSlot.UNKNOWN -> {}
            }
        }
        windTimestamps = familyTimestamps { sims[it]?.u == true && sims[it]?.v == true }
        currentTimestamps = familyTimestamps { sims[it]?.cu == true && sims[it]?.cv == true }
        pressureTimestamps = familyTimestamps { sims[it]?.pressure == true }
        waveTimestamps = familyTimestamps { sims[it]?.wh == true && sims[it]?.wd == true }
        waveHeightTimestamps = familyTimestamps { sims[it]?.wh == true }
        wavePeriodTimestamps = familyTimestamps { sims[it]?.wp == true }
        seaTempTimestamps = familyTimestamps { sims[it]?.st == true }
        airTempTimestamps = familyTimestamps { sims[it]?.at == true }
        precipTimestamps = familyTimestamps { sims[it]?.pr == true }
    }

    /** Metadata-only steps for consumers that read timestamps/headers (scrubber, layers): arrays are placeholders. */
    fun placeholderSteps(): List<TimeStepGrid> = groups.map { (t, h) ->
        TimeStepGrid(t, null, null, null, null, null, null, null, h)
    }

    fun entriesAt(timestamp: Long): List<GribMessageEntry> = entries.filter { it.timestamp == timestamp && it.merges && it.slot != null && it.slot != GribParamSlot.UNKNOWN }
}
