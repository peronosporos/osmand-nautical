package net.osmand.plus.plugins.nautical.dr

import io.mockk.mockk
import net.osmand.plus.OsmandApplication
import net.osmand.plus.settings.backend.OsmandSettings
import net.osmand.plus.settings.backend.TestOsmandSettings
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * NAUTICAL_DR_LAST_LAT/LON persist the dead-reckoning fix that a resumed DR
 * session projects from. They used to be float-backed, which truncated the
 * double estimated fix on every persist (a float ULP at Aegean latitudes is
 * about 4e-6 degrees, roughly 0.4 m per axis) and resumed DR from the
 * offset point. These tests pin full double round-trip fidelity through a
 * real OsmandSettings over the in-memory TestSettingsAPI.
 */
class DrFixPersistencePrecisionTest {

	private fun testSettings(): OsmandSettings {
		val app = mockk<OsmandApplication>(relaxed = true)
		return TestOsmandSettings.create(app)
	}

	@Test
	fun `DR last fix round-trips full double precision`() {
		val settings = testSettings()
		val lat = 37.98765432109
		val lon = 23.76543210987
		settings.NAUTICAL_DR_LAST_LAT.set(lat)
		settings.NAUTICAL_DR_LAST_LON.set(lon)
		assertEquals(lat, settings.NAUTICAL_DR_LAST_LAT.get(), 0.0)
		assertEquals(lon, settings.NAUTICAL_DR_LAST_LON.get(), 0.0)
	}

	@Test
	fun `DR last fix defaults to zero and resets to exact zero`() {
		val settings = testSettings()
		// Fresh settings must read as "no persisted fix" (0.0), the same
		// sentinel DeadReckoningViewModel.restoreState() and
		// stopDeadReckoning() compare against.
		assertEquals(0.0, settings.NAUTICAL_DR_LAST_LAT.get(), 0.0)
		assertEquals(0.0, settings.NAUTICAL_DR_LAST_LON.get(), 0.0)
		settings.NAUTICAL_DR_LAST_LAT.set(37.5)
		settings.NAUTICAL_DR_LAST_LON.set(23.5)
		settings.NAUTICAL_DR_LAST_LAT.set(0.0)
		settings.NAUTICAL_DR_LAST_LON.set(0.0)
		assertEquals(0.0, settings.NAUTICAL_DR_LAST_LAT.get(), 0.0)
		assertEquals(0.0, settings.NAUTICAL_DR_LAST_LON.get(), 0.0)
	}
}
