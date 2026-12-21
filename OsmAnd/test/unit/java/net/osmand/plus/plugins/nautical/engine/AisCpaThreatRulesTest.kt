package net.osmand.plus.plugins.nautical.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AisCpaThreatRulesTest {

    @Test
    fun testWarningTimeSecondsConvertsMinutes() {
        assertEquals(0.0, AisCpaThreatRules.warningTimeSeconds(0.0), 0.0)
        assertEquals(600.0, AisCpaThreatRules.warningTimeSeconds(10.0), 0.0)
        assertEquals(900.0, AisCpaThreatRules.warningTimeSeconds(15.0), 0.0)
        assertEquals(3600.0, AisCpaThreatRules.warningTimeSeconds(60.0), 0.0)
    }

    @Test
    fun testThreatWithinConfiguredBounds() {
        // 0.5 NM away, 5 minutes to CPA, warning set to 1.0 NM / 10 min.
        assertTrue(AisCpaThreatRules.isThreat(0.5, 300.0, 1.0, 10.0))
    }

    @Test
    fun testThreatOutsideDistance() {
        assertFalse(AisCpaThreatRules.isThreat(1.5, 300.0, 1.0, 10.0))
    }

    @Test
    fun testThreatOutsideTime() {
        // 25 minutes to CPA exceeds the 10 minute warning window.
        assertFalse(AisCpaThreatRules.isThreat(0.5, 1500.0, 1.0, 10.0))
    }

    @Test
    fun testThreatRequiresFutureTcpa() {
        // Closest approach already passed.
        assertFalse(AisCpaThreatRules.isThreat(0.5, -120.0, 1.0, 10.0))
        assertFalse(AisCpaThreatRules.isThreat(0.5, 0.0, 1.0, 10.0))
    }

    @Test
    fun testDisabledWarningTimeNeverThreatens() {
        // 0 is the "disabled" settings entry.
        assertFalse(AisCpaThreatRules.isThreat(0.1, 30.0, 1.0, 0.0))
    }

    @Test
    fun testBoundaryInclusivity() {
        // At exactly the configured distance and time the rule fires
        // (matches the previous <= comparisons on both axes).
        assertTrue(AisCpaThreatRules.isThreat(1.0, 600.0, 1.0, 10.0))
    }

    @Test
    fun testNegativeCpaIsNotAThreat() {
        assertFalse(AisCpaThreatRules.isThreat(-0.3, 300.0, 1.0, 10.0))
    }

    @Test
    fun testMinutesSettingScalesHonestly() {
        // A "1 minute" warning must cover a target 40 seconds out (the old
        // raw comparison against seconds would have required tcpa <= 1s).
        assertTrue(AisCpaThreatRules.isThreat(0.5, 40.0, 1.0, 1.0))
        assertFalse(AisCpaThreatRules.isThreat(0.5, 90.0, 1.0, 1.0))
    }
}
