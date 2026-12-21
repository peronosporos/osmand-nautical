package net.osmand.plus.plugins.nautical.grib.parser

/**
 * Import diagnostics collected while decoding a GRIB file (EB1-02/EB1-12,
 * E43a implementation of the approved E42 design).
 *
 * The parsers previously logged every skip reason and left the UI blind:
 * unsupported packing, unsupported grid templates, non-surface levels and
 * unknown parameters produced empty layers with no surfaced explanation,
 * and unknown parameters were not even logged. This report collects every
 * category during the parse so the repository and the manager sheet can
 * surface "what did this file actually give us" (EB1-12) and a concrete
 * reason on failure.
 *
 * Pure object: no Android dependencies, so it stays JVM-testable if the
 * test tree ever opens for new files (it is read-only today).
 *
 * All user-visible strings here are canonical English by the audit's
 * standing convention; localization rides the res batch.
 */
class GribImportReport {

    /** GRIB messages recognized by the magic marker (per edition). */
    var messagesSeen: Int = 0
        private set

    /** Parameter fields successfully mapped into a grid (not messages). */
    var fieldsDecoded: Int = 0
        private set

    /** Distinct forecast timestamps that received at least one field. */
    var distinctSteps: Int = 0
        private set

    /** Messages dropped because the forecast timestamp failed validation. */
    var invalidTimestamps: Int = 0
        private set

    /** Packing template name -> messages skipped (GRIB2 non-simple packing). */
    val skippedPacking: MutableMap<String, Int> = LinkedHashMap()

    /** Grid template number -> messages skipped (unsupported geometry). */
    val skippedGridTemplates: MutableMap<Int, Int> = LinkedHashMap()

    /** "disc-cat-num@level" or "grib1-id@level" -> fields skipped (non-surface level, GRIB2 only). */
    val skippedLevelTypes: MutableMap<String, Int> = LinkedHashMap()

    /** "reason" -> fields skipped (E73: unsupported product-definition template or template/parameter combination). */
    val skippedProductTemplates: MutableMap<String, Int> = LinkedHashMap()

    /** "grib1-id@timeRange" -> fields skipped (E76: known parameter, unsupported time-range encoding). */
    val skippedTimeRanges: MutableMap<String, Int> = LinkedHashMap()

    /** "disc-cat-num" or "grib1-id" -> fields ignored (no known mapping). */
    val unknownParameters: MutableMap<String, Int> = LinkedHashMap()

    /** Parameter name -> fields decoded into an already-occupied slot's shadow. */
    val duplicateFields: MutableMap<String, Int> = LinkedHashMap()

    /** Canonical parameter name -> number of steps carrying it. */
    val parameterSteps: MutableMap<String, Int> = LinkedHashMap()

    /** Sum of decoded FloatArray bytes (4 bytes per point), the EB1-01 footprint signal. */
    var decodedFootprintBytes: Long = 0L
        private set

    /**
     * Largest single-timestamp decoded footprint (EB1-01/E43b): the residency
     * a paged store cannot avoid, and the cap signal - a timestep whose grids
     * exceed the budget cannot be held at all, so the import is refused.
     */
    var largestStepFootprintBytes: Long = 0L
        private set

    fun onMessageSeen() {
        messagesSeen++
    }

    fun onFieldDecoded(parameter: String, footprintBytes: Long) {
        fieldsDecoded++
        parameterSteps.merge(parameter, 1, Int::plus)
        decodedFootprintBytes += footprintBytes
    }

    fun onInvalidTimestamp() {
        invalidTimestamps++
    }

    fun onSkipPacking(templateName: String) {
        skippedPacking.merge(templateName, 1, Int::plus)
    }

    fun onSkipGridTemplate(template: Int) {
        skippedGridTemplates.merge(template, 1, Int::plus)
    }

    fun onSkipLevelType(key: String) {
        skippedLevelTypes.merge(key, 1, Int::plus)
    }

    fun onSkipProductTemplate(key: String) {
        skippedProductTemplates.merge(key, 1, Int::plus)
    }

    fun onSkipTimeRange(key: String) {
        skippedTimeRanges.merge(key, 1, Int::plus)
    }

    fun onUnknownParameter(key: String) {
        unknownParameters.merge(key, 1, Int::plus)
    }

    fun onDuplicateField(parameter: String) {
        duplicateFields.merge(parameter, 1, Int::plus)
    }

    fun onDistinctSteps(count: Int) {
        distinctSteps = count
    }

    fun onLargestStepFootprint(bytes: Long) {
        if (bytes > largestStepFootprintBytes) largestStepFootprintBytes = bytes
    }

    /** Largest single-timestep decoded footprint in whole megabytes (floor). */
    fun largestStepFootprintMegabytes(): Long = largestStepFootprintBytes / (1024L * 1024L)

    /** Decoded footprint in whole megabytes (floor), for the summary line. */
    fun footprintMegabytes(): Long = decodedFootprintBytes / (1024L * 1024L)

    val totalSkipped: Int
        get() = skippedPacking.values.sum() + skippedGridTemplates.values.sum() +
            skippedLevelTypes.values.sum() + skippedProductTemplates.values.sum() +
            skippedTimeRanges.values.sum() +
            unknownParameters.values.sum() + duplicateFields.values.sum() + invalidTimestamps

    /**
     * One-line canonical-English summary for a successful import, e.g.
     * "GRIB loaded: 10 steps, 12 fields (wind u, wind v, wave height), 48 MB".
     */
    fun summaryLine(): String {
        val params = if (parameterSteps.isEmpty()) "no known parameters"
        else parameterSteps.keys.joinToString(", ")
        val base = "$distinctSteps steps, $fieldsDecoded fields ($params)"
        val footprint = if (decodedFootprintBytes > 0) ", ${footprintMegabytes()} MB" else ""
        val skipped = if (totalSkipped > 0) "; $totalSkipped field(s) skipped" else ""
        return "GRIB loaded: $base$footprint$skipped"
    }

    /**
     * Canonical-English skip detail, empty when nothing was skipped, e.g.
     * "unsupported packing: JPEG 2000 Packing x3; unknown parameter: 0-2-99 x5".
     */
    fun skipDetail(): String {
        val parts = mutableListOf<String>()
        if (skippedPacking.isNotEmpty()) {
            parts += "unsupported packing: " + skippedPacking.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (skippedGridTemplates.isNotEmpty()) {
            parts += "unsupported grid template: " + skippedGridTemplates.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (skippedLevelTypes.isNotEmpty()) {
            parts += "non-surface level: " + skippedLevelTypes.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (skippedProductTemplates.isNotEmpty()) {
            parts += "unsupported product definition: " + skippedProductTemplates.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (skippedTimeRanges.isNotEmpty()) {
            parts += "unsupported time range: " + skippedTimeRanges.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (unknownParameters.isNotEmpty()) {
            parts += "unknown parameter: " + unknownParameters.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (duplicateFields.isNotEmpty()) {
            parts += "duplicate field: " + duplicateFields.entries.joinToString(", ") { "${it.key} x${it.value}" }
        }
        if (invalidTimestamps > 0) {
            parts += "invalid timestamps: $invalidTimestamps"
        }
        return parts.joinToString("; ")
    }

    /** True when the report explains a failure (nothing decoded despite messages). */
    fun explainsFailure(): Boolean = fieldsDecoded == 0 && (messagesSeen > 0 || totalSkipped > 0)
}

/**
 * Parse outcome carrying the decoded data (null on failure) together with
 * the diagnostics report, which is filled on every path including failures.
 */
data class GribParseOutcome(
    val data: GribGridData?,
    val report: GribImportReport
)
