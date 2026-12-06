package net.osmand.plus.plugins.nautical.nmea.generator

import java.util.Locale
import kotlin.math.abs

/**
 * Generator for outbound NMEA 0183 sentences (APB, RMB, etc.) used for autopilot
 * and external marine instrument synchronization.
 */
object NmeaSentenceGenerator {

    private val lock = Any()
    private val buffer = StringBuilder(256)

    /**
     * IEC 61162-1 / NMEA 0183 sentence limit: at most 82 characters including
     * the '$' delimiter, checksum and CR/LF terminator. The waypoint id is the
     * only free-length field in APB/RMB, so it is clamped to fit the budget.
     */
    private const val MAX_SENTENCE_LENGTH = 82

    /**
     * Generates a standard NMEA 0183 $--APB (Autopilot Sentence "B") message.
     */
    fun generateAPB(
        crossTrackErrorNm: Double,
        isSteerLeft: Boolean,
        bearingToDestTrue: Double,
        destWaypointId: String,
        xteValid: Boolean = true
    ): String = synchronized(lock) {
        buffer.setLength(0)
        
        // Per NMEA 0183, an empty cross-track field means "value not available";
        // emitting a fabricated 0.0 would tell the autopilot the vessel is on track.
        val xte = if (xteValid) String.format(Locale.US, "%.3f", abs(crossTrackErrorNm)) else ""
        val steerDir = if (!xteValid) "" else if (isSteerLeft) "L" else "R"
        val bearing = String.format(Locale.US, "%05.1f", (bearingToDestTrue + 360.0) % 360.0)
        val wpt = if (destWaypointId.isNotEmpty()) destWaypointId else "WAYPOINT"

        // Format: ECAPB,status1,status2,xte,steerDir,xteUnits,arrivalCircle,perpendicularPassed,bearingOriginToDest,bearingOriginToDestType,destWaypointId,bearingPresentToDest,bearingPresentToDestType,headingToSteer,headingToSteerType
        val prefix = "ECAPB,A,A,$xte,$steerDir,N,V,V,$bearing,T,"
        val suffix = ",$bearing,T,$bearing,T"
        return composeClamped(prefix, wpt, suffix)
    }

    /**
     * Generates a standard NMEA 0183 $--RMB (Recommended Minimum Navigation Information) message.
     */
    fun generateRMB(
        crossTrackErrorNm: Double,
        isSteerLeft: Boolean,
        destWaypointId: String,
        destLat: Double,
        destLon: Double,
        rangeNm: Double,
        bearingTrue: Double,
        closingVelocityKnots: Double,
        xteValid: Boolean = true
    ): String = synchronized(lock) {
        buffer.setLength(0)

        // See generateAPB: "no data" is expressed as an empty field, never as a fake 0.0.
        val xte = if (xteValid) String.format(Locale.US, "%.3f", abs(crossTrackErrorNm)) else ""
        val steerDir = if (!xteValid) "" else if (isSteerLeft) "L" else "R"
        val wpt = if (destWaypointId.isNotEmpty()) destWaypointId else "WAYPOINT"
        
        val absLat = abs(destLat)
        val latDeg = absLat.toInt()
        val latMin = (absLat - latDeg) * 60.0
        val latStr = String.format(Locale.US, "%02d%07.4f", latDeg, latMin)
        val latDir = if (destLat >= 0) "N" else "S"

        val absLon = abs(destLon)
        val lonDeg = absLon.toInt()
        val lonMin = (absLon - lonDeg) * 60.0
        val lonStr = String.format(Locale.US, "%03d%07.4f", lonDeg, lonMin)
        val lonDir = if (destLon >= 0) "E" else "W"

        val range = String.format(Locale.US, "%05.2f", maxOf(0.0, rangeNm))
        val bearing = String.format(Locale.US, "%05.1f", (bearingTrue + 360.0) % 360.0)
        val velocity = String.format(Locale.US, "%04.1f", maxOf(0.0, closingVelocityKnots))

        // Format: ECRMB,status,xte,steerDir,origWpt,destWpt,lat,latDir,lon,lonDir,range,bearing,velocity,arrivalStatus,faaMode
        val prefix = "ECRMB,A,$xte,$steerDir,,"
        val suffix = ",$latStr,$latDir,$lonStr,$lonDir,$range,$bearing,$velocity,V,A"
        return composeClamped(prefix, wpt, suffix)
    }

    /**
     * Generates a standard NMEA 0183 $--XTE (Cross-Track Error) message.
     */
    fun generateXTE(
        crossTrackErrorNm: Double,
        isSteerLeft: Boolean
    ): String = synchronized(lock) {
        buffer.setLength(0)

        val xte = String.format(Locale.US, "%.3f", abs(crossTrackErrorNm))
        val steerDir = if (isSteerLeft) "L" else "R"

        // Format: ECXTE,status1,status2,xte,steerDir,units,faaMode
        buffer.append("ECXTE,A,A,")
        buffer.append(xte).append(',')
        buffer.append(steerDir).append(',')
        buffer.append("N,A")

        val checksum = calculateChecksum(buffer)
        val sentence = "\$" + buffer.toString() + "*" + checksum + "\r\n"
        return sentence
    }

    /**
     * Builds "\$" + prefix + waypoint id + suffix with checksum and CR/LF. If
     * the result would exceed the IEC 61162-1 82-character limit, the waypoint
     * id is truncated by the excess and the sentence recomposed once.
     */
    private fun composeClamped(prefix: String, waypointId: String, suffix: String): String {
        var sentence = buildSentence(prefix, waypointId, suffix)
        val excess = sentence.length - MAX_SENTENCE_LENGTH
        if (excess > 0 && waypointId.isNotEmpty()) {
            val clamped = waypointId.dropLast(minOf(excess, waypointId.length))
            sentence = buildSentence(prefix, clamped, suffix)
        }
        return sentence
    }

    private fun buildSentence(prefix: String, waypointId: String, suffix: String): String {
        buffer.setLength(0)
        buffer.append(prefix)
        buffer.append(waypointId)
        buffer.append(suffix)
        val checksum = calculateChecksum(buffer)
        return "\$" + buffer.toString() + "*" + checksum + "\r\n"
    }

    /**
     * Calculates the NMEA 0183 2-character hexadecimal XOR checksum.
     */
    fun calculateChecksum(content: CharSequence): String {
        var sum = 0
        for (i in 0 until content.length) {
            sum = sum xor content[i].code
        }
        val hex = Integer.toHexString(sum).uppercase(Locale.US)
        return if (hex.length == 1) "0$hex" else hex
    }
}
