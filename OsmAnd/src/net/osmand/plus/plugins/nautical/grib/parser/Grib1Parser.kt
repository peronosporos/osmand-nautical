package net.osmand.plus.plugins.nautical.grib.parser

import net.osmand.PlatformUtil
import net.osmand.plus.plugins.nautical.utils.TemporalUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Arrays
import kotlin.math.pow

class Grib1Parser {
    private val log = PlatformUtil.getLog(Grib1Parser::class.java)

    /**
     * Pin-compatible legacy entry point (GribDecoderTest/GribRouteParsingTest
     * call this signature): returns only the decoded data. New callers use
     * [parseWithReport] to also receive the EB1-02 import diagnostics.
     */
    fun parse(bytes: ByteArray): GribGridData? = parseWithReport(bytes).data

    fun parseWithReport(bytes: ByteArray, onProgress: ((Float) -> Unit)? = null): GribParseOutcome {
        if (bytes.size < 8) return GribParseOutcome(null, GribImportReport())
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val report = GribImportReport()

        try {
            var offset = 0
            var globalHeader: GribHeader? = null
            // One step per distinct grid per timestamp (mixed-grid files).
            val timeSteps = mutableMapOf<Long, MutableList<MutableTimeStep>>()

            while (offset < (bytes.size - 8)) {
                // Section 0
                val magic = String(bytes.sliceArray(offset..(offset + 3)))
                if (magic != "GRIB") {
                    offset++
                    continue
                }

                // res wave 3 (EB1-12 determinate progress): the eager GRIB1
                // decode reports its scan position per message boundary;
                // the parse() wrapper (and its test pins) is unaffected.
                onProgress?.invoke(offset.toFloat() / bytes.size)

                val totalLength = ((bytes[offset + 4].toInt() and 0xFF) shl 16) or
                                  ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
                                  (bytes[offset + 6].toInt() and 0xFF)
                val edition = bytes[offset + 7].toInt()
                if (edition != 1) {
                    offset += 8
                    continue
                }

                val msgEnd = offset + totalLength
                if (msgEnd <= offset) {
                    // Zero or negative length would re-scan the same message
                    // forever and hang the parse coroutine.
                    log.warn("GRIB1: Non-advancing message length $totalLength at offset $offset")
                    break
                }
                report.onMessageSeen()
                
                // Section 1: PDS
                val pdsOffset = offset + 8
                // The PDS length is a 3-byte field (octets 1-3). Octet 1 is
                // zero for every real-world PDS length, so reading a single
                // byte yields 0 and misplaces every following section.
                val pdsActualLen = ((bytes[pdsOffset].toInt() and 0xFF) shl 16) or
                                   ((bytes[pdsOffset + 1].toInt() and 0xFF) shl 8) or
                                   (bytes[pdsOffset + 2].toInt() and 0xFF)
                
                val paramId = bytes[pdsOffset + 8].toInt() and 0xFF
                val unitOfTime = bytes[pdsOffset + 17].toInt() and 0xFF
                val p1 = bytes[pdsOffset + 18].toInt() and 0xFF
                val p2 = bytes[pdsOffset + 19].toInt() and 0xFF
                val timeRange = bytes[pdsOffset + 20].toInt() and 0xFF
                // E70: the level octets (ON388 Section 2: octet 10 = type of
                // level, octets 11-12 = the height/pressure value). The 2 m
                // air temperature is TMP at level type 105 (specified height
                // level above ground, ON388 table 3) with the 2 m height.
                val levelType = bytes[pdsOffset + 9].toInt() and 0xFF
                val levelHeightM = ((bytes[pdsOffset + 10].toInt() and 0xFF) shl 8) or
                    (bytes[pdsOffset + 11].toInt() and 0xFF)
                
                val year = bytes[pdsOffset + 12].toInt() and 0xFF
                val month = bytes[pdsOffset + 13].toInt() and 0xFF
                val day = bytes[pdsOffset + 14].toInt() and 0xFF
                val hour = bytes[pdsOffset + 15].toInt() and 0xFF
                val minute = bytes[pdsOffset + 16].toInt() and 0xFF
                val century = bytes[pdsOffset + 24].toInt() and 0xFF
                
                val fullYear = (century - 1) * 100 + year
                val refTime = LocalDateTime.of(fullYear, month, day, hour, minute)
                    .toInstant(ZoneOffset.UTC).toEpochMilli()
                
                val forecastTime = when (timeRange) {
                    0 -> p1
                    10 -> (p1 shl 8) or p2
                    else -> p1
                }
                val timestamp = TemporalUtils.validate(refTime + convertToMillis(forecastTime, unitOfTime))
                if (timestamp == 0L) {
                    log.warn("GRIB1: Skipping message with invalid timestamp")
                    report.onInvalidTimestamp()
                    offset = msgEnd
                    continue
                }

                // E76 (ON388 table 5, fetched verbatim): time-range
                // indicator 4 is the accumulation (reference time + P1 to
                // reference time + P2, product valid at reference time +
                // P2). Element 061 APCP (ON388 table 2: total
                // precipitation, kg m-2) is an accumulation, so a
                // supported message gets its slot timestamp from P2 - the
                // generic forecastTime above would stamp it at the
                // interval START P1. The interval is only knowable for the
                // convertToMillis-verified time units; any other encoding
                // of 061 is reported and skipped at the mapping site
                // below instead of silently misdecoded as a rate.
                val apcpSupported = paramId == 61 && timeRange == 4 && p2 > p1 &&
                    unitOfTime in verifiedTimeUnits
                var apcpTimestamp = -1L
                if (apcpSupported) {
                    apcpTimestamp = TemporalUtils.validate(refTime + convertToMillis(p2, unitOfTime))
                    if (apcpTimestamp == 0L) {
                        log.warn("GRIB1: Skipping APCP message with invalid P2 timestamp")
                        report.onInvalidTimestamp()
                        offset = msgEnd
                        continue
                    }
                }

                // Section 2: GDS (Grid Description)
                var ni = 0
                var nj = 0
                var scanMode = 0
                var currentHeader: GribHeader? = null
                
                val hasGds = (bytes[pdsOffset + 7].toInt() and 0x80) != 0
                var gdsOffset = pdsOffset + pdsActualLen
                if (hasGds) {
                    val gdsLen = ((bytes[gdsOffset].toInt() and 0xFF) shl 16) or
                                 ((bytes[gdsOffset + 1].toInt() and 0xFF) shl 8) or
                                 (bytes[gdsOffset + 2].toInt() and 0xFF)
                    
                    val gridType = bytes[gdsOffset + 5].toInt() and 0xFF
                    if (gridType == 0) { // Lat/Lon grid
                        ni = buffer.getShort(gdsOffset + 6).toInt() and 0xFFFF
                        nj = buffer.getShort(gdsOffset + 8).toInt() and 0xFFFF
                        
                        // GRIB1 angles are 3 bytes signed in some fields, 4 in others.
                        // Actually, GDS for Lat/Lon:
                        // 6-7: Ni, 8-9: Nj, 10-12: Lat1, 13-15: Lon1, 16: Resolution flag, 17-19: Lat2, 20-22: Lon2, 23-24: Di, 25-26: Dj, 27: Scan mode
                        
                        val b10 = bytes[gdsOffset + 10].toInt()
                        val b11 = bytes[gdsOffset + 11].toInt()
                        val b12 = bytes[gdsOffset + 12].toInt()
                        val lat1v = decodeGrib1Angle(b10, b11, b12)
                        
                        val b13 = bytes[gdsOffset + 13].toInt()
                        val b14 = bytes[gdsOffset + 14].toInt()
                        val b15 = bytes[gdsOffset + 15].toInt()
                        val lon1v = decodeGrib1Angle(b13, b14, b15)
                        
                        val b17 = bytes[gdsOffset + 17].toInt()
                        val b18 = bytes[gdsOffset + 18].toInt()
                        val b19 = bytes[gdsOffset + 19].toInt()
                        val lat2v = decodeGrib1Angle(b17, b18, b19)
                        
                        val b20 = bytes[gdsOffset + 20].toInt()
                        val b21 = bytes[gdsOffset + 21].toInt()
                        val b22 = bytes[gdsOffset + 22].toInt()
                        val lon2v = decodeGrib1Angle(b20, b21, b22)
                        
                        scanMode = bytes[gdsOffset + 27].toInt() and 0xFF
                        
                        currentHeader = GribHeader(
                            latMin = minOf(lat1v, lat2v),
                            latMax = maxOf(lat1v, lat2v),
                            lonMin = minOf(lon1v, lon2v),
                            lonMax = maxOf(lon1v, lon2v),
                            latSteps = nj,
                            lonSteps = ni
                        )
                        globalHeader = currentHeader
                        gdsOffset += gdsLen
                    } else {
                        log.warn("Unsupported GRIB1 grid type: $gridType")
                        report.onSkipGridTemplate(gridType)
                        gdsOffset += gdsLen
                    }
                }

                // Section 3: BMS
                val hasBms = (bytes[pdsOffset + 7].toInt() and 0x40) != 0
                var bitMap: BooleanArray? = null
                var bmsOffset = gdsOffset
                if (hasBms) {
                    val bmsLen = ((bytes[bmsOffset].toInt() and 0xFF) shl 16) or
                                 ((bytes[bmsOffset + 1].toInt() and 0xFF) shl 8) or
                                 (bytes[bmsOffset + 2].toInt() and 0xFF)
                    bitMap = readBitMap(buffer, bmsOffset + 6, ni * nj)
                    bmsOffset += bmsLen
                }

                // Section 4: BDS
                val bdsOffset = bmsOffset
                if (currentHeader != null) {
                    val data = extractGrib1Data(buffer, bdsOffset, ni, nj, scanMode, bitMap, pdsOffset)
                    val step = stepFor(timeSteps, if (apcpSupported) apcpTimestamp else timestamp, currentHeader)
                    if (paramId == 61) {
                        // E76 (ON388 table 2): element 061 APCP is the
                        // accumulated total precipitation (kg m-2). Only
                        // the time-range-4 accumulation has a known
                        // interval, so it alone converts to the slot's
                        // precipitation-rate contract (kg m-2 s-1, the
                        // same contract as element 059 PRATE): the
                        // accumulated value divided by the P1..P2
                        // interval. Element 059 stays the direct-rate
                        // authority - a 061-derived rate only fills an
                        // empty precip grid, mirroring the wave-height
                        // convention (100 wins, 102/105 only fill).
                        if (apcpSupported) {
                            if (step.precipGrid == null) {
                                step.precipGrid = accumulatedToRate(
                                    data,
                                    convertToMillis(p2, unitOfTime) - convertToMillis(p1, unitOfTime)
                                )
                                report.onFieldDecoded("precipitation", data.size * 4L)
                            } else {
                                report.onDuplicateField("grib1-61")
                            }
                        } else {
                            report.onSkipTimeRange("grib1-61@$timeRange")
                        }
                    } else {
                        mapGrib1Parameter(paramId, levelType, levelHeightM, data, step, report)
                    }
                }

                offset = msgEnd
            }

            report.onDistinctSteps(timeSteps.size)
            return globalHeader?.let { h ->
                GribParseOutcome(GribGridData(h, timeSteps.values.flatten().map { it.toTimeStepGrid() }), report)
            } ?: GribParseOutcome(null, report)

        } catch (e: Exception) {
            log.error("Error parsing GRIB1: ${e.message}", e)
            return GribParseOutcome(null, report)
        }
    }

    /**
     * Returns the step for the given timestamp whose grid matches, creating it
     * when this is the first parameter on that grid.
     */
    private fun stepFor(
        timeSteps: MutableMap<Long, MutableList<MutableTimeStep>>,
        timestamp: Long,
        header: GribHeader
    ): MutableTimeStep {
        val steps = timeSteps.getOrPut(timestamp) { mutableListOf() }
        return steps.firstOrNull { it.header == header }
            ?: MutableTimeStep(timestamp, header).also { steps.add(it) }
    }

    private fun decodeGrib1Angle(b1: Int, b2: Int, b3: Int): Double {
        val sign = if ((b1 and 0x80) != 0) -1 else 1
        val value = ((b1 and 0x7F) shl 16) or ((b2 and 0xFF) shl 8) or (b3 and 0xFF)
        return sign * value / 1000.0
    }

    // E76: the ON388 table 4 units with a verified linear
    // convertToMillis mapping (0 minute, 1 hour, 2 day, 10 3 h, 11 6 h,
    // 12 12 h). The else branch of convertToMillis defaults unknown
    // units to hours, which is not a safe basis for an accumulation
    // interval, so the element-061 handling accepts only these.
    private val verifiedTimeUnits = setOf(0, 1, 2, 10, 11, 12)

    /**
     * E76: converts an accumulated amount (kg m-2 over the interval)
     * into the precipitation-rate slot contract (kg m-2 s-1): value
     * times 1000 / intervalMillis, the GRIB1 counterpart of the E73
     * GRIB2 0-1-8 conversion. intervalMillis must be positive (the
     * p2 > p1 and verified-unit gate guarantees it).
     */
    private fun accumulatedToRate(data: FloatArray, intervalMillis: Long): FloatArray {
        val rate = FloatArray(data.size)
        val factor = 1000.0f / intervalMillis
        for (i in data.indices) {
            rate[i] = data[i] * factor
        }
        return rate
    }

    private fun convertToMillis(value: Int, unit: Int): Long {
        return when (unit) {
            0 -> value * 60000L // Minutes
            1 -> value * 3600000L // Hours
            2 -> value * 86400000L // Days
            10 -> value * 3600000L * 3 // 3 Hours (Code table 4)
            11 -> value * 3600000L * 6 // 6 Hours
            12 -> value * 3600000L * 12 // 12 Hours
            else -> value * 3600000L
        }
    }

    private fun extractGrib1Data(buffer: ByteBuffer, bdsOffset: Int, ni: Int, nj: Int, scanMode: Int, bitMap: BooleanArray?, pdsOffset: Int): FloatArray {
        val bytes = buffer.array()
        val binaryScale = buffer.getShort(bdsOffset + 4).toInt()
        val referenceValue = decodeIbmFloat(buffer, bdsOffset + 6)
        val bitsPerValue = bytes[bdsOffset + 10].toInt() and 0xFF
        
        // Decimal scale is in PDS bytes 26-27 (signed short)
        val decimalScale = buffer.getShort(pdsOffset + 26).toInt()
        
        val bScale = 2.0.pow(binaryScale.toDouble())
        val dScale = 10.0.pow(-decimalScale.toDouble())

        val rawData = FloatArray(ni * nj)
        if (bitsPerValue == 0) {
            Arrays.fill(rawData, (referenceValue * dScale).toFloat())
            return normalizeGrid(rawData, ni, nj, scanMode)
        }

        val bitReader = BitReader(buffer, bdsOffset + 11)
        for (i in 0 until (ni * nj)) {
            if (bitMap == null || bitMap[i]) {
                val packed = bitReader.readBits(bitsPerValue)
                rawData[i] = ((referenceValue + packed * bScale) * dScale).toFloat()
            } else {
                rawData[i] = Float.NaN
            }
        }
        return normalizeGrid(rawData, ni, nj, scanMode)
    }

    private fun readBitMap(buffer: ByteBuffer, startOffset: Int, size: Int): BooleanArray {
        val bitmap = BooleanArray(size)
        var bitOffset = startOffset.toLong() * 8
        for (i in 0 until size) {
            val byteIdx = (bitOffset / 8).toInt()
            val bitIdx = (7 - (bitOffset % 8)).toInt()
            val bit = (buffer[byteIdx].toInt() and 0xFF shr bitIdx) and 1
            bitmap[i] = bit == 1
            bitOffset++
        }
        return bitmap
    }

    private fun normalizeGrid(rawData: FloatArray, ni: Int, nj: Int, scanMode: Int): FloatArray {
        val grid = FloatArray(ni * nj)
        val iDir = (scanMode shr 7) and 1 
        val jDir = (scanMode shr 6) and 1
        val consecutive = (scanMode shr 5) and 1
        val zigzag = (scanMode shr 4) and 1

        for (idx in rawData.indices) {
            var i: Int
            var j: Int
            if (consecutive == 0) {
                i = idx % ni
                j = idx / ni
            } else {
                i = idx / nj
                j = idx % nj
            }
            if (zigzag == 1 && j % 2 == 1) i = (ni - 1 - i)
            val targetI = if (iDir == 0) i else (ni - 1 - i)
            val targetJ = if (jDir == 1) j else (nj - 1 - j)
            if (targetI in 0 until ni && targetJ in 0 until nj) {
                grid[targetJ * ni + targetI] = rawData[idx]
            }
        }
        return grid
    }

    private fun mapGrib1Parameter(id: Int, levelType: Int, levelHeightM: Int, data: FloatArray, step: MutableTimeStep, report: GribImportReport) {
        var mappedName: String? = null
        var duplicate = false
        // ON388 table 2. Pressure (1) and pressure reduced to MSL (2) are in
        // Pa; the data model and every consumer work in hPa, so the unit is
        // converted at the parse seam. The MSL value (2) wins when a file
        // carries both; the surface value (1) only fills an empty grid.
        // Wave parameters: 100 is the significant height of the COMBINED
        // wind waves and swell (HTSGW), which is what the wave grids must
        // show; 102/105 (wind-wave/swell height) only fill the height grid
        // when no combined height is in the file. 101/104/107 are the
        // wind-wave, swell and primary wave DIRECTIONS in degrees. The
        // old mapping read 102 as the combined height and 103, the mean
        // PERIOD of wind waves in seconds, as a direction; periods
        // (103/106) map nowhere.
        // E70 (ON388 table 2, verified verbatim at nco.ncep.noaa.gov):
        // 080 = WTMP (water temperature, K) feeds the sea-temperature grid;
        // 059 = PRATE (precipitation rate, kg m-2 s-1) feeds the precip
        // grid; 011 = TMP (temperature, K) feeds the AIR-temperature grid
        // ONLY at the 2 m level (type 105, ON388 table 3, height value 2 -
        // the same 2 m semantics as the E63 GRIB2 mapping); any other level
        // is reported as a level skip rather than mislabeled. The
        // wind-wave period (103) still maps nowhere by design: the E63
        // period slot carries the COMBINED wind-wave + swell period, which
        // the GRIB1 wind-wave-only element is not.
        // E76: element 061 (APCP, accumulated total precipitation) is
        // handled BEFORE this mapping table - it is an accumulation, not
        // an instantaneous field, and only its time-range-4 encoding has
        // a known interval to convert to the rate contract, so it never
        // reaches the table's unknown-parameter branch.
        when (id) {
            33 -> { step.uGrid = data; mappedName = "wind u" }
            34 -> { step.vGrid = data; mappedName = "wind v" }
            1 -> if (step.pressureGrid == null) { step.pressureGrid = pascalsToHpa(data); mappedName = "pressure" } else duplicate = true
            2 -> { step.pressureGrid = pascalsToHpa(data); mappedName = "pressure" }
            49 -> { step.currentUGrid = data; mappedName = "current u" }
            50 -> { step.currentVGrid = data; mappedName = "current v" }
            100 -> { step.waveHeightGrid = data; mappedName = "wave height" }
            102 -> if (step.waveHeightGrid == null) { step.waveHeightGrid = data; mappedName = "wave height" } else duplicate = true
            105 -> if (step.waveHeightGrid == null) { step.waveHeightGrid = data; mappedName = "wave height" } else duplicate = true
            101 -> { step.waveDirectionGrid = data; mappedName = "wave direction" }
            104 -> if (step.waveDirectionGrid == null) { step.waveDirectionGrid = data; mappedName = "wave direction" } else duplicate = true
            107 -> if (step.waveDirectionGrid == null) { step.waveDirectionGrid = data; mappedName = "wave direction" } else duplicate = true
            80 -> { step.seaTempGrid = data; mappedName = "sea temperature" }
            59 -> { step.precipGrid = data; mappedName = "precipitation" }
            11 -> if (levelType == 105 && levelHeightM == 2) {
                step.airTempGrid = data; mappedName = "air temperature"
            } else {
                report.onSkipLevelType("grib1-11@$levelType/$levelHeightM")
            }
        }
        // EB1-02: nothing is silently ignored any more - every field is a
        // decode, a duplicate-slot shadow, or an unknown-parameter skip
        // (e.g. wave periods 103/106 now surface instead of vanishing).
        when {
            mappedName != null -> report.onFieldDecoded(mappedName, data.size * 4L)
            duplicate -> report.onDuplicateField("grib1-$id")
            else -> report.onUnknownParameter("grib1-$id")
        }
    }

    private fun pascalsToHpa(pascals: FloatArray): FloatArray {
        val hpa = FloatArray(pascals.size)
        for (i in pascals.indices) {
            hpa[i] = pascals[i] / 100.0f
        }
        return hpa
    }

    /**
     * Decodes the BDS reference value (octets 11-14) from IBM mainframe
     * single-precision: 1 sign bit, 7-bit base-16 exponent with excess 64 and
     * a 24-bit hex fraction (ON388). The GRIB1 BDS must NOT be read with the
     * IEEE 754 decoder; only the GRIB2 DRS reference value is IEEE. A zero
     * reference is all-zero bytes in both encodings, which is why
     * self-authored zero-reference fixtures could never catch this.
     */
    private fun decodeIbmFloat(buffer: ByteBuffer, offset: Int): Double {
        val bits = buffer.getInt(offset)
        val sign = if (bits < 0) -1 else 1
        val exponent = (bits ushr 24) and 0x7F
        val fraction = bits and 0x00FFFFFF
        return sign * (fraction / 16777216.0) * Math.pow(16.0, (exponent - 64).toDouble())
    }

    private class BitReader(private val buffer: ByteBuffer, startOffset: Int) {
        private var bitOffset = startOffset.toLong() * 8
        fun readBits(n: Int): Long {
            if (n == 0) return 0
            var value = 0L
            var bitsLeft = n
            while (bitsLeft > 0) {
                val byteIdx = (bitOffset / 8).toInt()
                val bitIdx = (bitOffset % 8).toInt()
                val bitsInByte = 8 - bitIdx
                val toRead = minOf(bitsLeft, bitsInByte)
                val mask = (0xFF shr bitIdx) and (0xFF shl (bitsInByte - toRead))
                val shift = bitsInByte - toRead
                val bits = (buffer[byteIdx].toInt() and mask) shr shift
                value = (value shl toRead) or (bits.toLong() and ((1L shl toRead) - 1))
                bitOffset += toRead
                bitsLeft -= toRead
            }
            return value
        }
    }

    private class MutableTimeStep(val timestamp: Long, val header: GribHeader) {
        var uGrid: FloatArray? = null
        var vGrid: FloatArray? = null
        var pressureGrid: FloatArray? = null
        var waveHeightGrid: FloatArray? = null
        var waveDirectionGrid: FloatArray? = null
        var currentUGrid: FloatArray? = null
        var currentVGrid: FloatArray? = null
        // E70: the ON388-verified conditions slots (kelvin, kelvin,
        // kg m-2 s-1 - the same raw-unit contract as the E63 GRIB2 slots).
        var seaTempGrid: FloatArray? = null
        var airTempGrid: FloatArray? = null
        var precipGrid: FloatArray? = null

        fun toTimeStepGrid() = TimeStepGrid(
            timestamp,
            uGrid,
            vGrid,
            pressureGrid,
            waveHeightGrid,
            waveDirectionGrid,
            currentUGrid,
            currentVGrid,
            header,
            seaTempGrid = seaTempGrid,
            airTempGrid = airTempGrid,
            precipGrid = precipGrid
        )
    }
}
