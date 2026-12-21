package net.osmand.plus.plugins.nautical.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for AisTrailCodec, the pure codec behind persisted AIS target
 * trails introduced in the U41 trail-persistence round.
 */
class AisTrailCodecTest {

    @Test
    fun prefKeyUsesStablePrefix() {
        assertEquals("ais_trail_123456789", AisTrailCodec.prefKey(123456789))
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val points = listOf(
            37.98123 to 23.74567,
            37.98345 to 23.74890,
            37.98567 to 23.75123
        )
        val encoded = AisTrailCodec.encode(points)
        val decoded = AisTrailCodec.decode(encoded)
        assertEquals(points.size, decoded.size)
        for (i in points.indices) {
            assertEquals(points[i].first, decoded[i].first, 1e-9)
            assertEquals(points[i].second, decoded[i].second, 1e-9)
        }
    }

    @Test
    fun roundTripHelperAgrees() {
        val points = listOf(12.34567 to -45.67890)
        assertTrue(AisTrailCodec.roundTrips(points, AisTrailCodec.encode(points)))
    }

    @Test
    fun negativeCoordinatesSurviveRoundTrip() {
        val points = listOf(-33.85678 to -151.21543)
        val decoded = AisTrailCodec.decode(AisTrailCodec.encode(points))
        assertEquals(1, decoded.size)
        assertEquals(-33.85678, decoded[0].first, 1e-9)
        assertEquals(-151.21543, decoded[0].second, 1e-9)
    }

    @Test
    fun encodeCapsToMaxPoints() {
        val points = (1..500).map { it.toDouble() * 0.01 to (it.toDouble() * 0.02) }
        val encoded = AisTrailCodec.encode(points)
        val decoded = AisTrailCodec.decode(encoded)
        assertEquals(AisTrailCodec.MAX_POINTS, decoded.size)
        // Keeps the MOST RECENT points, matching the in-memory list order.
        assertEquals(points.last().first, decoded.last().first, 1e-9)
        assertEquals(points[500 - AisTrailCodec.MAX_POINTS].first, decoded.first().first, 1e-9)
    }

    @Test
    fun decodeHandlesNullAndBlank() {
        assertTrue(AisTrailCodec.decode(null).isEmpty())
        assertTrue(AisTrailCodec.decode("").isEmpty())
        assertTrue(AisTrailCodec.decode("   ").isEmpty())
    }

    @Test
    fun decodeSkipsMalformedTokens() {
        val raw = "37.50000,23.50000;junk;37.60000;37.70000,23.70000;,,"
        val decoded = AisTrailCodec.decode(raw)
        assertEquals(2, decoded.size)
        assertEquals(37.50000, decoded[0].first, 1e-9)
        assertEquals(37.70000, decoded[1].first, 1e-9)
    }

    @Test
    fun decodeDropsInvalidCoordinates() {
        val raw = "91.00000,23.50000;37.50000,200.00000;37.50000,23.50000"
        val decoded = AisTrailCodec.decode(raw)
        assertEquals(1, decoded.size)
        assertEquals(37.50000, decoded[0].first, 1e-9)
    }

    @Test
    fun decodeCapsAtMaxPoints() {
        val token = "1.00000,2.00000"
        val raw = (1..300).joinToString(";") { token }
        val decoded = AisTrailCodec.decode(raw)
        assertEquals(AisTrailCodec.MAX_POINTS, decoded.size)
    }

    @Test
    fun encodeOfEmptyListIsDecodableToEmpty() {
        assertTrue(AisTrailCodec.decode(AisTrailCodec.encode(emptyList())).isEmpty())
    }
}
