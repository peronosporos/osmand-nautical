package net.osmand.plus.plugins.nautical.nmea.generator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for NmeaSentenceGenerator: sentence structure, checksum and the
 * IEC 61162-1 82-character sentence limit (79 payload characters plus the
 * '$' delimiter and CR/LF terminator).
 */
class NmeaSentenceGeneratorTest {

    private fun checksumOf(sentence: String): String {
        val body = sentence.substring(1, sentence.indexOf('*'))
        return NmeaSentenceGenerator.calculateChecksum(body)
    }

    @Test
    fun testApbSentenceStructureAndChecksum() {
        val sentence = NmeaSentenceGenerator.generateAPB(0.25, true, 123.4, "TESTWP")
        assertTrue(sentence.startsWith("\$ECAPB,A,A,0.250,L,N,V,V,123.4,T,TESTWP,123.4,T,123.4,T*"))
        assertTrue(sentence.endsWith("\r\n"))
        assertTrue("sentence must fit the 82-char limit: " + sentence.length, sentence.length <= 82)
        assertEquals(checksumOf(sentence), sentence.substring(sentence.indexOf('*') + 1, sentence.indexOf('*') + 3))
    }

    @Test
    fun testApbLongWaypointIdIsClamped() {
        val longId = "VERYLONGWAYPOINTID1234567890123456789012345678901234567890123456789"
        val sentence = NmeaSentenceGenerator.generateAPB(12.345, false, 359.9, longId)
        assertTrue("clamped sentence must fit the 82-char limit: " + sentence.length, sentence.length <= 82)
        assertTrue(sentence.startsWith("\$ECAPB,A,A,"))
        assertTrue(sentence.endsWith("\r\n"))
        assertEquals(checksumOf(sentence), sentence.substring(sentence.indexOf('*') + 1, sentence.indexOf('*') + 3))
    }

    @Test
    fun testRmbLongWaypointIdIsClamped() {
        val longId = "VERYLONGWAYPOINTID1234567890123456789012345678901234567890123456789"
        val sentence = NmeaSentenceGenerator.generateRMB(
            3.5, true, longId, 37.9, 23.5, 12.34, 245.6, 7.8
        )
        assertTrue("clamped sentence must fit the 82-char limit: " + sentence.length, sentence.length <= 82)
        assertTrue(sentence.startsWith("\$ECRMB,A,"))
        assertTrue(sentence.endsWith("\r\n"))
        assertEquals(checksumOf(sentence), sentence.substring(sentence.indexOf('*') + 1, sentence.indexOf('*') + 3))
    }

    @Test
    fun testXteSentenceStructure() {
        val sentence = NmeaSentenceGenerator.generateXTE(0.123, true)
        assertTrue(sentence.startsWith("\$ECXTE,A,A,0.123,L,N,A*"))
        assertTrue(sentence.endsWith("\r\n"))
        assertTrue(sentence.length <= 82)
    }
}
