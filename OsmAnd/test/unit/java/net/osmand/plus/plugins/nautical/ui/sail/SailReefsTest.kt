package net.osmand.plus.plugins.nautical.ui.sail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for SailReefs, the pure reef-selector policy introduced in the
 * U41 round so the sail inventory honors each sail's maxReefs metadata.
 */
class SailReefsTest {

    @Test
    fun nullMaxReefsKeepsHistoricDefaultOfThree() {
        assertEquals(3, SailReefs.effectiveMaxReefs(null))
        assertTrue(SailReefs.isSelectorVisible(null))
    }

    @Test
    fun explicitMaxReefsIsHonored() {
        assertEquals(2, SailReefs.effectiveMaxReefs(2))
        assertEquals(0, SailReefs.effectiveMaxReefs(0))
        assertEquals(3, SailReefs.effectiveMaxReefs(3))
    }

    @Test
    fun oversizedMetadataIsClampedToUiCapacity() {
        // A server claiming maxReefs = 7 cannot show 7 buttons; the layout
        // only has 0..3.
        assertEquals(3, SailReefs.effectiveMaxReefs(7))
        assertEquals(3, SailReefs.effectiveMaxReefs(10))
    }

    @Test
    fun negativeMetadataIsClampedToZero() {
        assertEquals(0, SailReefs.effectiveMaxReefs(-1))
        assertFalse(SailReefs.isSelectorVisible(-1))
    }

    @Test
    fun nonReefableSailHidesSelector() {
        assertEquals(0, SailReefs.effectiveMaxReefs(0))
        assertFalse(SailReefs.isSelectorVisible(0))
    }

    @Test
    fun reefsClampIntoOwnCapacity() {
        assertEquals(2, SailReefs.clampReefs(3, 2))
        assertEquals(1, SailReefs.clampReefs(1, 2))
        assertEquals(0, SailReefs.clampReefs(0, 2))
        assertEquals(3, SailReefs.clampReefs(3, null))
        assertEquals(2, SailReefs.clampReefs(2, 7))
    }

    @Test
    fun nullOrNegativeReefsDisplayAsZero() {
        assertEquals(0, SailReefs.clampReefs(null, 3))
        assertEquals(0, SailReefs.clampReefs(-2, 3))
        assertEquals(0, SailReefs.clampReefs(5, 0))
    }

    @Test
    fun contradictoryMetadataShowsClampedSelection() {
        // Server says reefs = 3 but maxReefs = 2: display 2, not a
        // nonexistent third button.
        assertEquals(2, SailReefs.clampReefs(3, 2))
    }
}
