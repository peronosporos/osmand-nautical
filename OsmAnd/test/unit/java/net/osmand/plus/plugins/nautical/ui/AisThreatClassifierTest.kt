package net.osmand.plus.plugins.nautical.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AisThreatClassifierTest {

    private val defaultWarningDistNm = 1.0

    @Test
    fun testCpaDangerIsAlwaysDanger() {
        val level = AisThreatClassifier.classify(
            isCpaDanger = true,
            cpaNm = null,
            tcpaSeconds = null,
            sogKnots = null,
            rangeMeters = Double.MAX_VALUE,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.DANGER, level)
    }

    @Test
    fun testCautionWithinScaledCpaBand() {
        // With the default 1.0 NM warning distance the caution band stays
        // at the previous 2.0 NM behavior.
        val level = AisThreatClassifier.classify(
            isCpaDanger = false,
            cpaNm = 1.5,
            tcpaSeconds = 600.0,
            sogKnots = 0.0,
            rangeMeters = 50_000.0,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.CAUTION, level)
    }

    @Test
    fun testCautionBandScalesWithSettings() {
        // A 0.25 NM warning distance narrows the caution band to 0.5 NM.
        val inside = AisThreatClassifier.classify(
            isCpaDanger = false, cpaNm = 0.4, tcpaSeconds = 300.0,
            sogKnots = 0.0, rangeMeters = Double.MAX_VALUE,
            cpaWarningDistanceNm = 0.25
        )
        val outside = AisThreatClassifier.classify(
            isCpaDanger = false, cpaNm = 0.8, tcpaSeconds = 300.0,
            sogKnots = 0.0, rangeMeters = Double.MAX_VALUE,
            cpaWarningDistanceNm = 0.25
        )
        assertEquals(AisThreatLevel.CAUTION, inside)
        assertEquals(AisThreatLevel.SAFE, outside)
    }

    @Test
    fun testPastClosestApproachIsSafeOrCautionOnlyByProximity() {
        // CPA already reached: the CPA band must not apply.
        val level = AisThreatClassifier.classify(
            isCpaDanger = false,
            cpaNm = 1.5,
            tcpaSeconds = -60.0,
            sogKnots = 0.0,
            rangeMeters = Double.MAX_VALUE,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.SAFE, level)
    }

    @Test
    fun testCloseAndFastIsCaution() {
        val level = AisThreatClassifier.classify(
            isCpaDanger = false,
            cpaNm = null,
            tcpaSeconds = null,
            sogKnots = 5.0,
            rangeMeters = 1000.0,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.CAUTION, level)
    }

    @Test
    fun testCloseButAnchoredIsSafe() {
        // Inside 2 NM but not moving: no caution.
        val level = AisThreatClassifier.classify(
            isCpaDanger = false,
            cpaNm = null,
            tcpaSeconds = null,
            sogKnots = 0.3,
            rangeMeters = 1000.0,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.SAFE, level)
    }

    @Test
    fun testFarAndSlowIsSafe() {
        val level = AisThreatClassifier.classify(
            isCpaDanger = false,
            cpaNm = 8.0,
            tcpaSeconds = 3600.0,
            sogKnots = 12.0,
            rangeMeters = 100_000.0,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.SAFE, level)
    }

    @Test
    fun testUnknownSogTreatedAsStationary() {
        val level = AisThreatClassifier.classify(
            isCpaDanger = false,
            cpaNm = null,
            tcpaSeconds = null,
            sogKnots = null,
            rangeMeters = 1000.0,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.SAFE, level)
    }

    @Test
    fun testUnknownRangeDisablesCloseAndFastOnly() {
        // Range unknown: close-and-fast cannot fire, CPA band still can.
        val byCpa = AisThreatClassifier.classify(
            isCpaDanger = false, cpaNm = 1.0, tcpaSeconds = 300.0,
            sogKnots = 20.0, rangeMeters = Double.MAX_VALUE,
            cpaWarningDistanceNm = defaultWarningDistNm
        )
        assertEquals(AisThreatLevel.CAUTION, byCpa)
    }
}
