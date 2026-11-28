package net.osmand.plus.plugins.nautical.ui

/**
 * Threat badge classification shared by the AIS target list and the AIS
 * details dialog CPA chip.
 *
 * Previously the list badge used hardcoded 1.0/2.0 NM bands, the details
 * chip used hardcoded 0.5/1.5 NM bands, and the danger banner used the
 * user-configured CPA warning thresholds, so the three surfaces could
 * disagree about the same target. All surfaces now derive their level
 * from the configured warning distance.
 */
enum class AisThreatLevel {
    DANGER,
    CAUTION,
    SAFE
}

object AisThreatClassifier {

    /**
     * The caution band is the danger band widened by this factor, so a
     * default 1.0 NM warning distance keeps the previous 2.0 NM caution
     * behavior while still following user configuration.
     */
    const val CAUTION_RANGE_FACTOR: Double = 2.0

    /** Close-and-fast rule: inside this range a moving contact is a caution. */
    const val CAUTION_CLOSE_RANGE_METERS: Double = 3704.0

    /** SOG above which a close contact counts as moving. */
    const val CAUTION_MIN_SOG_KNOTS: Double = 0.5

    /**
     * @param isCpaDanger true when the full configurable CPA warning rule
     *   (or a server-side collision notification) marks the target as
     *   dangerous; the classifier does not recompute that rule.
     * @param cpaNm predicted CPA distance in nautical miles, if known.
     * @param tcpaSeconds time to closest approach in seconds, if known.
     * @param sogKnots target speed over ground in knots, if reported.
     * @param rangeMeters current range from own vessel (meters);
     *   Double.MAX_VALUE when unknown.
     * @param cpaWarningDistanceNm the user-configured CPA warning
     *   distance in nautical miles.
     */
    @JvmStatic
    fun classify(
        isCpaDanger: Boolean,
        cpaNm: Double?,
        tcpaSeconds: Double?,
        sogKnots: Double?,
        rangeMeters: Double,
        cpaWarningDistanceNm: Double
    ): AisThreatLevel {
        if (isCpaDanger) {
            return AisThreatLevel.DANGER
        }
        val cpaCaution = cpaNm != null &&
            tcpaSeconds != null &&
            tcpaSeconds > 0.0 &&
            cpaNm < CAUTION_RANGE_FACTOR * cpaWarningDistanceNm
        val closeAndFast = (sogKnots ?: 0.0) > CAUTION_MIN_SOG_KNOTS &&
            rangeMeters < CAUTION_CLOSE_RANGE_METERS
        return if (cpaCaution || closeAndFast) {
            AisThreatLevel.CAUTION
        } else {
            AisThreatLevel.SAFE
        }
    }
}
