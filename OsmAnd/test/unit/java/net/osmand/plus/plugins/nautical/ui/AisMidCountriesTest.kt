package net.osmand.plus.plugins.nautical.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AisMidCountriesTest {

    @Test
    fun testCroatiaIsNotGreeceOrUnitedStates() {
        // 238 was previously mis-assigned to Greece by the inline table.
        assertEquals("Croatia", AisMidCountries.countryForMmsi(238123456))
        assertEquals("Croatia", AisMidCountries.countryForMid(238))
    }

    @Test
    fun testGreece() {
        assertEquals("Greece", AisMidCountries.countryForMid(237))
        assertEquals("Greece", AisMidCountries.countryForMid(239))
        assertEquals("Greece", AisMidCountries.countryForMid(240))
        assertEquals("Greece", AisMidCountries.countryForMid(241))
    }

    @Test
    fun testCyprusIsNotGermany() {
        // 212 was previously swallowed by the 211..218 Germany range.
        assertEquals("Cyprus", AisMidCountries.countryForMid(209))
        assertEquals("Cyprus", AisMidCountries.countryForMid(210))
        assertEquals("Cyprus", AisMidCountries.countryForMid(212))
        assertEquals("Germany", AisMidCountries.countryForMid(211))
        assertEquals("Germany", AisMidCountries.countryForMid(218))
        assertNull(AisMidCountries.countryForMid(213))
    }

    @Test
    fun testHungaryIsNotMorocco() {
        // 243 was previously swallowed by the 242..243 Morocco range.
        assertEquals("Morocco", AisMidCountries.countryForMid(242))
        assertEquals("Hungary", AisMidCountries.countryForMid(243))
    }

    @Test
    fun testAlbaniaIsOnly201() {
        // 202-204 were previously swallowed by the 201..204 Albania range.
        assertEquals("Albania", AisMidCountries.countryForMid(201))
        assertEquals("Andorra", AisMidCountries.countryForMid(202))
        assertEquals("Austria", AisMidCountries.countryForMid(203))
    }

    @Test
    fun testUnitedStatesBlocks() {
        assertEquals("United States", AisMidCountries.countryForMid(338))
        assertEquals("United States", AisMidCountries.countryForMid(366))
        assertEquals("United States", AisMidCountries.countryForMid(369))
        assertNull(AisMidCountries.countryForMid(339))
    }

    @Test
    fun testOtherAssignments() {
        assertEquals("United Kingdom", AisMidCountries.countryForMid(232))
        assertEquals("France", AisMidCountries.countryForMid(228))
        assertEquals("Netherlands", AisMidCountries.countryForMmsi(244123456))
        assertEquals("Australia", AisMidCountries.countryForMid(503))
        assertEquals("New Zealand", AisMidCountries.countryForMid(512))
    }

    @Test
    fun testUnknownMidIsNull() {
        assertNull(AisMidCountries.countryForMid(999))
        assertNull(AisMidCountries.countryForMid(204))
        assertNull(AisMidCountries.countryForMid(231))
    }

    @Test
    fun testShortMmsiResolvesOrIsNull() {
        assertEquals("Albania", AisMidCountries.countryForMmsi(201))
        assertNull(AisMidCountries.countryForMmsi(5))
        assertNull(AisMidCountries.countryForMmsi(0))
    }
}
