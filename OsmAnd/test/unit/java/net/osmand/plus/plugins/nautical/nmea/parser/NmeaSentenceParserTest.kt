package net.osmand.plus.plugins.nautical.nmea.parser

import io.mockk.mockk
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.network.LivePerformanceData
import org.junit.Assert.*
import org.junit.Test

class NmeaSentenceParserTest {

    private val app = mockk<OsmandApplication>()
    private val parser = NmeaSentenceParser(app)

    @Test
    fun testParseRMC() {
        val sentence = "\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A"
        val delta = parser.parse(sentence)
        
        assertNotNull(delta)
        val updates = delta?.updates
        assertNotNull(updates)
        assertEquals(1, updates?.size)
        
        val values = updates!![0].values!!
        assertNotNull(values)
        
        // SOG: 22.4 knots * 0.514444 = 11.5235456 m/s
        val sogValue = values.find { it.path == LivePerformanceData.PATH_SOG }
        assertNotNull(sogValue)
        assertEquals(11.5235456, sogValue?.value as Double, 0.0001)
        
        // COG: 84.4 degrees = 1.473 radians
        val cogValue = values.find { it.path == LivePerformanceData.PATH_COG }
        assertNotNull(cogValue)
        assertEquals(Math.toRadians(84.4), cogValue?.value as Double, 0.0001)
    }

    @Test
    fun testParseMWV() {
        val sentence = "\$IIMWV,214.8,T,05.1,N,A*00"
        val delta = parser.parse(sentence)
        
        assertNotNull(delta)
        val values = delta?.updates!![0].values!!
        
        // TWS: 5.1 knots * 0.514444 = 2.6236644 m/s
        val twsValue = values.find { it.path == LivePerformanceData.PATH_TWS }
        assertNotNull(twsValue)
        assertEquals(2.6236644, twsValue?.value as Double, 0.0001)
        
        // TWA: 214.8 degrees = 3.7489 radians
        val twaValue = values.find { it.path == LivePerformanceData.PATH_TWA }
        assertNotNull(twaValue)
        assertEquals(Math.toRadians(214.8), twaValue?.value as Double, 0.0001)
    }

    @Test
    fun testParseDBT() {
        val sentence = "\$IIDBT,033.1,f,010.1,M,005.4,F*11"
        val delta = parser.parse(sentence)
        
        assertNotNull(delta)
        val values = delta?.updates!![0].values!!
        
        val depthValue = values.find { it.path == LivePerformanceData.PATH_DEPTH }
        assertNotNull(depthValue)
        assertEquals(10.1, depthValue?.value as Double, 0.0001)
    }

    @Test
    fun testParseInvalid() {
        assertNull(parser.parse("INVALID"))
        assertNull(parser.parse("\$GPXXX,1,2,3*00"))
    }

    @Test
    fun testParseCorruptedChecksum() {
        // Correct is 6A. Change to 6B.
        val sentence = "\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6B"
        assertNull(parser.parse(sentence))
    }

    @Test
    fun testParseAIS() {
        // !AIVDM,...
        val sentence = "!AIVDM,1,1,,A,13u9P80000OrqunE9S`000000000,0*28"
        // Our parser doesn't parse AIVDM payload yet, but it should validate it
        // and return empty values (or null if no recognized fragments)
        // Wait, parseRMC, parseMWV, parseDepth only handle RMC, MWV, DBT, DBS.
        // So AIVDM should return null (emptyList values).
        assertNull(parser.parse(sentence))
    }

    @Test
    fun testParseVTGRejectsCogSentinel() {
        // 360.0 is the "not available" sentinel; SOG stays valid and must survive.
        val sentinel = "\$GPVTG,360.0,T,,M,005.5,N,010.2,K,A*0B"
        val sentinelDelta = parser.parse(sentinel)
        assertNotNull(sentinelDelta)
        val sentinelValues = sentinelDelta?.updates!![0].values!!
        assertNull(sentinelValues.find { it.path == LivePerformanceData.PATH_COG })
        assertNotNull(sentinelValues.find { it.path == LivePerformanceData.PATH_SOG })

        // A valid COG must still pass through.
        val valid = "\$GPVTG,054.7,T,033.4,M,005.5,N,010.2,K,A*22"
        val validDelta = parser.parse(valid)
        assertNotNull(validDelta)
        val validValues = validDelta?.updates!![0].values!!
        val cogValue = validValues.find { it.path == LivePerformanceData.PATH_COG }
        assertNotNull(cogValue)
        assertEquals(Math.toRadians(54.7), cogValue?.value as Double, 0.000001)
    }

    @Test
    fun testParseVHWRejectsImpossibleSpeed() {
        // 999.9 knots (514.4 m/s) is beyond any boat speed; the headings must survive.
        val bad = "\$IIVHW,213.5,T,208.0,M,999.9,N,1851.6,K*61"
        val badDelta = parser.parse(bad)
        assertNotNull(badDelta)
        val badValues = badDelta?.updates!![0].values!!
        assertNull(badValues.find { it.path == LivePerformanceData.PATH_STW })
        assertEquals(Math.toRadians(213.5), badValues.find { it.path == LivePerformanceData.PATH_HEADING_TRUE }?.value as Double, 0.000001)
        assertEquals(Math.toRadians(208.0), badValues.find { it.path == LivePerformanceData.PATH_HEADING_MAG }?.value as Double, 0.000001)

        // A plausible speed still passes.
        val valid = "\$IIVHW,213.5,T,208.0,M,5.5,N,10.2,K*69"
        val validDelta = parser.parse(valid)
        assertNotNull(validDelta)
        val validValues = validDelta?.updates!![0].values!!
        val stwValue = validValues.find { it.path == LivePerformanceData.PATH_STW }
        assertNotNull(stwValue)
        assertEquals(5.5 * 0.514444, stwValue?.value as Double, 0.000001)
    }

    @Test
    fun testParseMWVRejectsUnknownUnit() {
        // "S" is not one of the K/M/N unit codes the parser can interpret.
        assertNull(parser.parse("\$IIMWV,214.8,T,05.1,S,A*1D"))
        // An empty unit field cannot be interpreted either.
        assertNull(parser.parse("\$IIMWV,214.8,T,05.1,,A*4E"))
        // A known unit still parses.
        val valid = parser.parse("\$IIMWV,214.8,T,05.1,N,A*00")
        assertNotNull(valid)
    }

    @Test
    fun testParseGGARejectsZeroFixQuality() {
        // Quality 0 means no fix: stale coordinates must not surface as a position.
        val noFix = "\$GPGGA,123519,4807.038,N,01131.000,E,0,08,0.9,545.4,M,46.9,M,,*46"
        val noFixDelta = parser.parse(noFix)
        assertNotNull(noFixDelta)
        val noFixValues = noFixDelta?.updates!![0].values!!
        assertNull(noFixValues.find { it.path == LivePerformanceData.PATH_POSITION })

        // Quality 1 (GPS fix) yields the position.
        val fix = "\$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47"
        val fixDelta = parser.parse(fix)
        assertNotNull(fixDelta)
        val fixValues = fixDelta?.updates!![0].values!!
        val posValue = fixValues.find { it.path == LivePerformanceData.PATH_POSITION }
        assertNotNull(posValue)
        val pos = posValue?.value as Map<*, *>
        assertEquals(48.1173, pos["latitude"] as Double, 0.0001)
        assertEquals(11.516666666666667, pos["longitude"] as Double, 0.0001)
    }
}
