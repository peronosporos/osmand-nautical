package net.osmand.plus.plugins.nautical.engine

/**
 * Single source of truth for the AIS CPA warning rule.
 *
 * Unit contract (the reason this object exists): the
 * NAUTICAL_AIS_CPA_WARNING_TIME preference stores MINUTES (the settings
 * UI offers 0 = disabled, 1..60 minutes), while every runtime TCPA value
 * in this plugin is SECONDS (AisObject.cpa.tcpa is hours, always
 * multiplied by 3600 first; MarineState.tcpa is seconds). Several call
 * sites used to compare the minutes preference directly against TCPA
 * seconds, so a user-configured "10 minute" warning only ever fired
 * inside the final 10 seconds before closest approach.
 */
object AisCpaThreatRules {

    /** Converts the minutes preference to the seconds unit used by TCPA. */
    @JvmStatic
    fun warningTimeSeconds(warningTimeMinutes: Double): Double = warningTimeMinutes * 60.0

    /**
     * The shared CPA threat rule: a target is a threat when its predicted
     * CPA lies inside the configured warning distance AND its time to CPA
     * is in the future AND within the configured warning time.
     *
     * A warning time of 0 (the "disabled" settings entry) can never be
     * satisfied, which keeps the feature opt-in.
     */
    @JvmStatic
    fun isThreat(
        cpaNm: Double,
        tcpaSeconds: Double,
        cpaWarningDistanceNm: Double,
        cpaWarningTimeMinutes: Double
    ): Boolean =
        cpaNm in 0.0..cpaWarningDistanceNm &&
            tcpaSeconds > 0.0 &&
            tcpaSeconds <= warningTimeSeconds(cpaWarningTimeMinutes)
}
