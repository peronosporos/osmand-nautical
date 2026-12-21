package net.osmand.plus.plugins.nautical.grib.parser

import net.osmand.PlatformUtil
import net.osmand.plus.plugins.nautical.utils.TemporalUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Arrays
import kotlin.math.pow

class UnsupportedGribException(message: String) : Exception(message)

class GribParser {
    private val log = PlatformUtil.getLog(GribParser::class.java)

    /**
     * Pin-compatible legacy entry point (GribDecoderTest/GribRouteParsingTest
     * call this signature): returns only the decoded data. New callers use
     * [parseWithReport] (eager, diagnostics included) or [buildIndex] +
     * [decodeStepGroups] (EB1-01 paged path).
     */
    @Throws(UnsupportedGribException::class)
    fun parse(bytes: ByteArray): GribGridData? = parseWithReport(bytes).data

    /**
     * Eager path (EB1-02 report + fully decoded GribGridData): the index is
     * built first (headers only, report collected there exactly once) and
     * then every timestep is decoded, so the eager output and the paged
     * store's on-demand decode share one classification source.
     */
    @Throws(UnsupportedGribException::class)
    fun parseWithReport(bytes: ByteArray): GribParseOutcome {
        val index = buildIndex(bytes)
        if (index.header == null || index.groups.isEmpty()) return GribParseOutcome(null, index.report)
        val steps = mutableListOf<TimeStepGrid>()
        for (t in index.timestampsInOrder) {
            steps.addAll(decodeStepGroups(index, t))
        }
        return GribParseOutcome(GribGridData(index.header, steps), index.report)
    }

    /**
     * EB1-01 (E43b): walks the file's message headers WITHOUT decoding any
     * data section, producing the per-message index (entries + groups) and
     * the EB1-02 import report (every skip category and the slot
     * classification is visible in the headers, so this pass is the single
     * collection site; the decode paths never re-collect).
     */
    @Throws(UnsupportedGribException::class)
    fun buildIndex(bytes: ByteArray, onProgress: ((Float) -> Unit)? = null): GribFileIndex {
        if (bytes.size < 16) return GribFileIndex(bytes, null, emptyList(), emptyList(), GribImportReport())
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val report = GribImportReport()

        var globalHeader: GribHeader? = null
        val entries = mutableListOf<GribMessageEntry>()
        val groupOrder = mutableListOf<Pair<Long, GribHeader>>()
        val groupSeen = HashSet<Pair<Long, GribHeader>>()
        // Slot-occupancy simulation state (mirrors the eager merge rules).
        val pressureOccupied = HashMap<Pair<Long, GribHeader>, Boolean>()
        val stepFootprint = HashMap<Long, Long>()

        try {
            var offset = 0
            while (offset < (bytes.size - 4)) {
                // Section 0: Indicator Section
                val magic = String(bytes.sliceArray(offset..(offset + 3)))
                if (magic != "GRIB") {
                    offset++
                    continue
                }

                // res wave 3 (EB1-12 determinate progress): report the scan
                // position at each GRIB message boundary; garbage regions are
                // rare and byte-level granularity is not worth a callback
                // per skipped byte. The callback is nullable and defaulted so
                // every existing call site (and the eager parse() pins) is
                // unaffected.
                onProgress?.invoke(offset.toFloat() / bytes.size)

                val discipline = bytes[offset + 6].toInt() and 0xFF
                val edition = bytes[offset + 7].toInt()
                if (edition != 2) {
                    throw UnsupportedGribException("GRIB Edition $edition is not supported. Please use Edition 2.")
                }

                val totalLength = buffer.getLong(offset + 8)
                val msgEnd = offset + totalLength.toInt()
                if (msgEnd <= offset) {
                    // A zero or negative total length would re-scan the same
                    // message forever and hang the parse coroutine (which
                    // cannot be cancelled while busy-looping).
                    log.warn("GRIB: Non-advancing message length $totalLength at offset $offset")
                    break
                }
                report.onMessageSeen()

                // Pre-scan sections for this message
                val sections = scanSections(bytes, offset + 16, msgEnd)

                // Section 1: Identification
                val sec1 = sections[1]
                var refTime = 0L
                if (sec1 != null) {
                    val year = buffer.getShort(sec1 + 12).toInt()
                    val month = bytes[sec1 + 14].toInt() and 0xFF
                    val day = bytes[sec1 + 15].toInt() and 0xFF
                    val hour = bytes[sec1 + 16].toInt() and 0xFF
                    val minute = bytes[sec1 + 17].toInt() and 0xFF
                    val second = bytes[sec1 + 18].toInt() and 0xFF
                    refTime = LocalDateTime.of(year, month, day, hour, minute, second)
                        .toInstant(ZoneOffset.UTC).toEpochMilli()
                }

                // Section 3: Grid Definition
                val sec3 = sections[3]
                var ni = 0
                var nj = 0
                var scanMode = 0
                var currentHeader: GribHeader? = null
                if (sec3 != null) {
                    val template = buffer.getShort(sec3 + 12).toInt()
                    if (template == 0) { // Equidistant Cylindrical
                        ni = buffer.getInt(sec3 + 30)
                        nj = buffer.getInt(sec3 + 34)
                        val lat1 = buffer.getInt(sec3 + 46) / 1000000.0
                        val lon1 = buffer.getInt(sec3 + 50) / 1000000.0
                        val lat2 = buffer.getInt(sec3 + 55) / 1000000.0
                        val lon2 = buffer.getInt(sec3 + 59) / 1000000.0
                        scanMode = bytes[sec3 + 71].toInt() and 0xFF

                        currentHeader = GribHeader(
                            latMin = minOf(lat1, lat2),
                            latMax = maxOf(lat1, lat2),
                            lonMin = minOf(lon1, lon2),
                            lonMax = maxOf(lon1, lon2),
                            latSteps = nj,
                            lonSteps = ni,
                        )
                        globalHeader = currentHeader
                    } else if (template == 10) { // Mercator
                        ni = buffer.getInt(sec3 + 30)
                        nj = buffer.getInt(sec3 + 34)
                        val lat1 = buffer.getInt(sec3 + 38) / 1000000.0
                        val lon1 = buffer.getInt(sec3 + 42) / 1000000.0
                        val lat2 = buffer.getInt(sec3 + 51) / 1000000.0
                        val lon2 = buffer.getInt(sec3 + 55) / 1000000.0
                        // Template 3.10: scanning mode is octet 60 of section 3.
                        scanMode = bytes[sec3 + 59].toInt() and 0xFF

                        currentHeader = GribHeader(
                            latMin = minOf(lat1, lat2),
                            latMax = maxOf(lat1, lat2),
                            lonMin = minOf(lon1, lon2),
                            lonMax = maxOf(lon1, lon2),
                            latSteps = nj,
                            lonSteps = ni,
                        )
                        globalHeader = currentHeader
                    } else {
                        log.warn("Unsupported GRIB Grid Template: $template")
                        report.onSkipGridTemplate(template)
                    }
                }

                // Section 4: Product Definition. The group key is created for
                // every gated entry (mirroring the eager stepFor, including
                // entries later classified as skips), so the placeholder step
                // list matches the eager group list exactly.
                val sec4 = sections[4]
                if ((sec4 != null) && (currentHeader != null)) {
                    val cat = bytes[sec4 + 9].toInt() and 0xFF
                    val num = bytes[sec4 + 10].toInt() and 0xFF
                    val timeUnit = bytes[sec4 + 17].toInt() and 0xFF
                    val forecastTime = buffer.getInt(sec4 + 18)

                    val timestamp = TemporalUtils.validate(refTime + convertToMillis(forecastTime, timeUnit))
                    if (timestamp == 0L) {
                        log.warn("GRIB: Skipping message with invalid timestamp")
                        report.onInvalidTimestamp()
                        // IN-ROUND FIX (E43b): this branch previously did a
                        // bare `continue` WITHOUT advancing the offset, so a
                        // single invalid-timestamp message re-scanned itself
                        // forever and hung the parse coroutine; Grib1Parser
                        // already advanced correctly.
                        offset = msgEnd
                        continue
                    }

                    // Section 5, 6, 7 required for data
                    val sec5 = sections[5]
                    val sec6 = sections[6]
                    val sec7 = sections[7]

                    if ((sec5 != null) && (sec7 != null)) {
                        val groupKey = timestamp to currentHeader
                        if (groupSeen.add(groupKey)) groupOrder.add(groupKey)

                        // Type of first fixed surface is octet 23 (code
                        // table 4.5) in BOTH supported product templates; the
                        // data model holds ONE surface grid per parameter, so
                        // fields at other levels must not feed it.
                        val levelType = bytes[sec4 + 22].toInt() and 0xFF
                        val packingTemplate = buffer.getShort(sec5 + 9).toInt()
                        // E73: the product-definition template gate (octets
                        // 8-9 of section 4). Every message was previously
                        // parsed under template 4.0 assumptions; the gate
                        // keeps 4.0 (the verified instantaneous layout the
                        // classification was written against), supports 4.8
                        // for the accumulated total precipitation (0-1-8)
                        // whose interval-to-rate conversion the statistical
                        // processing block defines, and REPORTS every other
                        // template instead of silently parsing it under 4.0
                        // assumptions (the E72 fresh-inspection finding).
                        val productTemplate = buffer.getShort(sec4 + 7).toInt()
                        var slot = GribParamSlot.UNKNOWN
                        var precipRateScale = 1.0
                        var productSkip: String? = null
                        when (productTemplate) {
                            0 -> {
                                // E63: the level type joins the classification
                                // so the 2 m air temperature (0-0-0 @ 103) is
                                // distinguished from other 0-0-0 fields; every
                                // legacy slot is level-agnostic and classifies
                                // exactly as before.
                                slot = gribParamSlotOf(discipline, cat, num, levelType)
                                if (slot == GribParamSlot.UNKNOWN && discipline == 0 && cat == 1 && num == 8) {
                                    // 0-1-8 at template 4.0: the known total
                                    // precipitation parameter with NO encoded
                                    // accumulation interval - not a rate, and
                                    // scaling it would fabricate one.
                                    productSkip = "0-1-8 at template 4.0 without an accumulation interval"
                                }
                            }
                            8 -> {
                                // PDT 4.8 (verified against the NCEP GRIB2
                                // documentation): octet 42 = number of time
                                // ranges, 47 = statistical process (code
                                // table 4.10; 1 = accumulation), 49 = unit of
                                // the range length (code table 4.4), 50-53 =
                                // the range length. Only a single-range
                                // accumulation of 0-1-8 converts honestly
                                // into the rate slot; statistically processed
                                // values of other parameters are not the
                                // instantaneous quantities the slots expect.
                                val sectionLength = buffer.getInt(sec4)
                                if (sectionLength < 58) {
                                    productSkip = "template 4.8 with a truncated statistical block"
                                } else {
                                    val timeRanges = bytes[sec4 + 41].toInt() and 0xFF
                                    val statisticalProcess = bytes[sec4 + 46].toInt() and 0xFF
                                    val rangeUnit = bytes[sec4 + 48].toInt() and 0xFF
                                    val rangeLength = buffer.getInt(sec4 + 49)
                                    when {
                                        timeRanges != 1 -> productSkip = "template 4.8 with $timeRanges time ranges"
                                        statisticalProcess != 1 -> productSkip = "template 4.8 statistical process $statisticalProcess"
                                        discipline == 0 && cat == 1 && num == 8 && rangeLength > 0 -> {
                                            val intervalMillis = convertToMillis(rangeLength, rangeUnit)
                                            if (intervalMillis > 0) {
                                                slot = GribParamSlot.PRECIP_RATE
                                                precipRateScale = 1000.0 / intervalMillis
                                            } else {
                                                productSkip = "template 4.8 with an unconvertible time unit $rangeUnit"
                                            }
                                        }
                                        discipline == 0 && cat == 1 && num == 8 -> productSkip = "template 4.8 with a zero-length accumulation"
                                        else -> productSkip = "$discipline-$cat-$num at template 4.8 is statistically processed"
                                    }
                                }
                            }
                            else -> productSkip = "template $productTemplate"
                        }
                        var merges = false

                        if (productSkip != null) {
                            log.warn("GRIB: skipping $discipline-$cat-$num: $productSkip")
                            report.onSkipProductTemplate(productSkip)
                        } else if (levelType != 1 && levelType != 101 && levelType != 103) {
                            log.warn("GRIB: skipping $discipline-$cat-$num at level type $levelType: only surface-family fields feed the surface grids")
                            report.onSkipLevelType("$discipline-$cat-$num@$levelType")
                        } else {
                            // The eager path reported unsupported packing from
                            // inside the data decode but STILL merged the
                            // NaN-filled grid into its slot; mirror that here
                            // (the field counts as decoded AND skipped).
                            if (packingTemplate != 0) {
                                val templateName = packingTemplateName(packingTemplate)
                                log.warn("GRIB: Packing $templateName is not supported. Please use Simple Packing.")
                                report.onSkipPacking(templateName)
                            }
                            when (slot) {
                                GribParamSlot.UNKNOWN -> report.onUnknownParameter("$discipline-$cat-$num")
                                else -> {
                                    // PRESSURE_SURFACE only fills an empty pressure
                                    // slot (PRMSL wins); a shadow onto an occupied
                                    // slot is dropped and reported (E43a semantics).
                                    if (slot == GribParamSlot.PRESSURE_SURFACE && pressureOccupied[groupKey] == true) {
                                        report.onDuplicateField("$discipline-$cat-$num")
                                    } else {
                                        merges = true
                                        report.onFieldDecoded(slot.parameterName, ni.toLong() * nj.toLong() * 4L)
                                        if (slot == GribParamSlot.PRESSURE_SURFACE || slot == GribParamSlot.PRESSURE_MSL) {
                                            pressureOccupied[groupKey] = true
                                        }
                                        val fp = ni.toLong() * nj.toLong() * 4L
                                        stepFootprint[timestamp] = (stepFootprint[timestamp] ?: 0L) + fp
                                    }
                                }
                            }
                        }

                        entries.add(
                            GribMessageEntry(
                                timestamp, currentHeader, discipline, cat, num, levelType,
                                packingTemplate, sec5, sec6, sec7, ni, nj, scanMode,
                                merges, if (merges) slot else null, precipRateScale
                            )
                        )
                    }
                }

                offset = msgEnd
            }

            for (fp in stepFootprint.values) report.onLargestStepFootprint(fp)
            report.onDistinctSteps(groupSeen.map { it.first }.distinct().size)
            return GribFileIndex(bytes, globalHeader, entries, groupOrder, report)

        } catch (e: UnsupportedGribException) {
            // Propagate so callers can tell an unsupported edition apart from
            // a broken file (GribRepository switches to UNSUPPORTED_EDITION on
            // this exception). The generic catch below used to swallow it.
            throw e
        } catch (e: Exception) {
            log.error("Error indexing GRIB bytes: ${e.message}", e)
            // Eager behavior on a mid-walk exception was data = null with the
            // partially collected report preserved; an invalid index (null
            // header, no groups) reproduces that for both call paths.
            return GribFileIndex(bytes, null, emptyList(), emptyList(), report)
        }
    }

    /**
     * EB1-01 (E43b): decodes every field of ONE forecast timestamp (all its
     * grid-variant groups, in the eager merge order) without touching any
     * other timestep. Report collection never happens here (the index pass
     * owns it).
     */
    fun decodeStepGroups(index: GribFileIndex, timestamp: Long): List<TimeStepGrid> {
        val groupsAt = index.groups.filter { it.first == timestamp }
        if (groupsAt.isEmpty()) return emptyList()
        val byGroup = LinkedHashMap<Pair<Long, GribHeader>, MutableTimeStep>()
        for (g in groupsAt) byGroup[g] = MutableTimeStep(g.first, g.second)

        val buffer = ByteBuffer.wrap(index.bytes).order(ByteOrder.BIG_ENDIAN)
        for (entry in index.entriesAt(timestamp)) {
            val slot = entry.slot ?: continue
            val step = byGroup[timestamp to entry.header] ?: continue
            var data = decodeFieldData(buffer, entry)
            if (slot == GribParamSlot.PRECIP_RATE && entry.precipRateScale != 1.0) {
                // E73: the accumulated total (kg m-2 over the encoded
                // interval) converts into the rate the slot expects
                // (kg m-2 s-1); NaN stays NaN.
                val scale = entry.precipRateScale.toFloat()
                for (i in data.indices) if (!data[i].isNaN()) data[i] *= scale
            }
            mergeSlot(slot, data, step)
        }
        return byGroup.values.map { it.toTimeStepGrid() }
    }

    /**
     * Decode-time slot assignment. This MUST stay in lockstep with the
     * index-time classification in [buildIndex] (both switch on
     * [GribParamSlot], the single classification source), so the on-demand
     * decode produces exactly the grids the eager path built.
     */
    private fun mergeSlot(slot: GribParamSlot, data: FloatArray, step: MutableTimeStep) {
        when (slot) {
            GribParamSlot.WIND_U -> step.uGrid = data
            GribParamSlot.WIND_V -> step.vGrid = data
            GribParamSlot.PRESSURE_SURFACE, GribParamSlot.PRESSURE_MSL -> step.pressureGrid = pascalsToHpa(data)
            GribParamSlot.CURRENT_U -> step.currentUGrid = data
            GribParamSlot.CURRENT_V -> step.currentVGrid = data
            GribParamSlot.WAVE_HEIGHT -> step.waveHeightGrid = data
            GribParamSlot.WAVE_DIRECTION -> step.waveDirectionGrid = data
            // E63: the four new slots merge raw units (s / K / K / kg m-2 s-1);
            // the display layer converts (period seconds pass through).
            GribParamSlot.WAVE_PERIOD -> step.wavePeriodGrid = data
            GribParamSlot.SEA_TEMP -> step.seaTempGrid = data
            GribParamSlot.AIR_TEMP -> step.airTempGrid = data
            GribParamSlot.PRECIP_RATE -> step.precipGrid = data
            GribParamSlot.UNKNOWN -> {}
        }
    }

    private fun packingTemplateName(template: Int): String {
        return when (template) {
            2 -> "Complex Packing"
            3 -> "Complex Packing & Spatial Differencing"
            40 -> "JPEG 2000 Packing"
            41 -> "PNG Packing"
            else -> "Template $template"
        }
    }

    /**
     * Decodes one indexed field's data section (EB1-01: extracted from the
     * old inline extractData so a single message can be decoded on demand).
     * Unsupported packing fills NaN, exactly as the eager path did; the
     * skip REPORTING lives in the index pass, never here.
     */
    private fun decodeFieldData(buffer: ByteBuffer, entry: GribMessageEntry): FloatArray {
        val sec5 = entry.sec5
        val referenceValue = buffer.getFloat(sec5 + 11)
        val binaryScale = buffer.getShort(sec5 + 15).toInt()
        val decimalScale = buffer.getShort(sec5 + 17).toInt()
        val bitsPerValue = buffer[sec5 + 19].toInt() and 0xFF
        val ni = entry.ni
        val nj = entry.nj

        if (bitsPerValue == 0) return FloatArray(ni * nj) { (referenceValue * 10.0.pow(-decimalScale.toDouble())).toFloat() }

        // Section 6: Bit-map
        var bitMap: BooleanArray? = null
        if (entry.sec6 != null) {
            val bitMapIndicator = buffer[entry.sec6 + 5].toInt() and 0xFF
            if (bitMapIndicator == 0) {
                bitMap = readBitMap(buffer, entry.sec6 + 6, ni * nj)
            }
        }

        // Section 7: Data
        val bScale = 2.0.pow(binaryScale.toDouble())
        val dScale = 10.0.pow(-decimalScale.toDouble())

        val rawData = FloatArray(ni * nj)

        if (entry.packingTemplate == 0) { // Simple packing
            val bitReader = BitReader(buffer, entry.sec7 + 5)
            for (i in 0 until (ni * nj)) {
                if (bitMap == null || bitMap[i]) {
                    val packed = bitReader.readBits(bitsPerValue)
                    rawData[i] = ((referenceValue + packed * bScale) * dScale).toFloat()
                } else {
                    rawData[i] = Float.NaN
                }
            }
        } else {
            Arrays.fill(rawData, Float.NaN)
        }

        return normalizeGrid(rawData, ni, nj, entry.scanMode)
    }

    private fun scanSections(bytes: ByteArray, startOffset: Int, msgEnd: Int): Map<Int, Int> {
        val sections = mutableMapOf<Int, Int>()
        var offset = startOffset
        val buffer = ByteBuffer.wrap(bytes)
        while (offset < (msgEnd - 4)) {
            val length = buffer.getInt(offset)
            if (length <= 0) break
            val num = bytes[offset + 4].toInt() and 0xFF
            sections[num] = offset
            offset += length
        }
        return sections
    }

    private fun convertToMillis(value: Int, unit: Int): Long {
        return when (unit) {
            0 -> value * 60000L // Minutes
            1 -> value * 3600000L // Hours
            2 -> value * 86400000L // Days
            3 -> value * 86400000L * 30 // Months (approx)
            4 -> value * 86400000L * 365 // Years (approx)
            5 -> value * 86400000L * 365 * 10 // Decade
            6 -> value * 86400000L * 365 * 30 // Normal
            7 -> value * 86400000L * 365 * 100 // Century
            // 8 and 9 are reserved in the NOAA/NCEP edition of Code Table 4.4;
            // later WMO editions define them as 3 and 6 hours. Files never use
            // them with the NOAA meaning, so treating them as 3/6 hours is the
            // safe interpretation under both editions.
            8 -> value * 3600000L * 3 // 3 Hours
            9 -> value * 3600000L * 6 // 6 Hours
            10 -> value * 3600000L * 3 // 3 Hours
            11 -> value * 3600000L * 6 // 6 Hours
            12 -> value * 3600000L * 12 // 12 Hours
            13 -> value * 1000L // Seconds
            else -> value * 3600000L // Default to hours
        }
    }

    private fun pascalsToHpa(pascals: FloatArray): FloatArray {
        val hpa = FloatArray(pascals.size)
        for (i in pascals.indices) {
            hpa[i] = pascals[i] / 100.0f
        }
        return hpa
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

        val iDir = (scanMode shr 7) and 1 // 0: +lon, 1: -lon
        val jDir = (scanMode shr 6) and 1 // 0: -lat, 1: +lat
        val consecutive = (scanMode shr 5) and 1 // 0: i consecutive, 1: j consecutive
        val zigzag = (scanMode shr 4) and 1 // 0: same direction, 1: alternate rows scan in opposite direction

        // We want grid[latIdx * ni + lonIdx] where latIdx 0 is latMin (South) and lonIdx 0 is lonMin (West)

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

            // Handle zigzag (alternate rows reversed)
            if (zigzag == 1 && j % 2 == 1) {
                i = (ni - 1 - i)
            }

            val targetI = if (iDir == 0) i else (ni - 1 - i)
            val targetJ = if (jDir == 1) j else (nj - 1 - j)

            if (targetI in 0 until ni && targetJ in 0 until nj) {
                grid[targetJ * ni + targetI] = rawData[idx]
            }
        }
        return grid
    }

    private class BitReader(private val buffer: ByteBuffer, startOffset: Int) {
        private var bitOffset = startOffset.toLong() * 8
        private val totalBits = buffer.capacity().toLong() * 8

        fun readBits(n: Int): Long {
            if (n == 0) return 0
            if (bitOffset + n > totalBits) return 0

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
        // E63: the four new parameter grids.
        var wavePeriodGrid: FloatArray? = null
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
            wavePeriodGrid,
            seaTempGrid,
            airTempGrid,
            precipGrid
        )
    }
}
