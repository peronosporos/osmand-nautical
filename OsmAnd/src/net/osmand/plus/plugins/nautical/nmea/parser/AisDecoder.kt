package net.osmand.plus.plugins.nautical.nmea.parser

import net.osmand.PlatformUtil
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.MarineStateConstants
import net.osmand.plus.plugins.nautical.network.DeltaMessage
import net.osmand.plus.plugins.nautical.network.Update
import net.osmand.plus.plugins.nautical.network.Value
import net.sf.marineapi.ais.message.AISMessage05
import net.sf.marineapi.ais.message.AISMessage09
import net.sf.marineapi.ais.message.AISMessage19
import net.sf.marineapi.ais.message.AISMessage21
import net.sf.marineapi.ais.message.AISMessage24
import net.sf.marineapi.ais.message.AISMessage27
import net.sf.marineapi.ais.message.AISPositionInfo
import net.sf.marineapi.ais.message.AISPositionReport
import net.sf.marineapi.ais.message.AISPositionReportB
import net.sf.marineapi.ais.message.AISMessage
import net.sf.marineapi.ais.parser.AISMessageFactory
import net.sf.marineapi.nmea.parser.SentenceFactory
import net.sf.marineapi.nmea.sentence.AISSentence

/**
 * Robust AIS NMEA decoder with strict range filtering.
 *
 * Decodes VDM/VDO sentences into Signal K style delta messages for the local
 * NMEA route (USB, Bluetooth, replay). Fragmented messages (e.g. type 5 static
 * data delivered over two VDM sentences) are assembled before decoding.
 */
object AisDecoder {
    private val log = PlatformUtil.getLog(AisDecoder::class.java)

    /**
     * Signal K style paths consumed by NauticalAisManager.updateAisTargetInternal.
     */
    const val PATH_MSG_TYPE = "ais.msgType"
    const val PATH_AID_TYPE = "ais.aidType"
    const val PATH_ETA = "ais.eta"
    const val PATH_RATE_OF_TURN = "navigation.rateOfTurn"
    const val PATH_POSITION_ACCURACY = "ais.positionAccuracy"
    const val PATH_POSITION_LATENCY = "ais.positionLatency"

    /**
     * AIS targets per ITU-R M.1371-5 and ITU-R M.585 include MMSI categories
     * outside the ship MID range: AtoN (99...), SAR aircraft (111...), SART
     * (972...), EPIRB (972/974/984...), MOB (986...) and handheld Class B
     * (8...). Any 9-digit MMSI is accepted here; the stricter
     * MarineStateConstants.isValidMmsi stays reserved for own-vessel identity.
     */
    private const val MIN_TARGET_MMSI = 100000000
    private const val MAX_TARGET_MMSI = 999999999

    /**
     * Incomplete multi-sentence AIS messages, keyed by message id (or radio
     * channel when the id is empty).
     */
    private val pendingFragments = HashMap<String, MutableList<AISSentence>>()

    /**
     * AIS text fields are fixed-width and @-padded, and marine-api trims only
     * whitespace, so names like "SEA GULL@@@@@@" would otherwise surface verbatim
     * in vessel lists.
     */
    private fun cleanAisText(value: String?): String = value?.trim('@', ' ')?.trim() ?: ""

    fun decode(sentence: String): DeltaMessage? {
        try {
            if (!sentence.contains("VDM") && !sentence.contains("VDO")) return null
            // EB2-02: the vendored SentenceValidator accepts checksum-less
            // sentences, which used to feed the safety-critical AIS path
            // unverified. The plugin seam now applies the same checksum policy
            // as NmeaSentenceParser (the GNSS route): a present-but-wrong
            // checksum always drops the sentence; a missing checksum is
            // governed by the same NAUTICAL_ALLOW_UNCHECKSUMMED_NMEA setting
            // (strict by default, like the GNSS path). With the plugin not
            // initialized (unit tests) a missing checksum is still accepted.
            if (!hasValidChecksum(sentence)) return null

            val s = SentenceFactory.instance.createParser(sentence) as? AISSentence ?: return null
            val message = assembleMessage(s) ?: return null

            val mmsi = message.mMSI
            if (mmsi < MIN_TARGET_MMSI || mmsi > MAX_TARGET_MMSI) return null

            val context = "vessels.urn:mrn:imo:mmsi:$mmsi"
            val values = mutableListOf<Value>()

            // Transport the AIS message type so the manager can classify the
            // target (Class B timeouts, AtoN icon, SAR aircraft) and re-run
            // AisObject.initObjectClass() when it changes.
            values.add(Value(PATH_MSG_TYPE, message.messageType))

            when (message) {
                is AISMessage05 -> {
                    values.add(Value("name", cleanAisText(message.name)))
                    values.add(Value("navigation.callsign", cleanAisText(message.callSign)))
                    values.add(Value("design.type", mapOf("id" to message.typeOfShipAndCargoType)))
                    values.add(Value("design.draft", message.maximumDraught))
                    values.add(Value(PATH_ETA, mapOf(
                        "month" to message.eTAMonth,
                        "day" to message.eTADay,
                        "hour" to message.eTAHour,
                        "minute" to message.eTAMinute
                    )))
                    values.add(Value("navigation.destination.commonName", cleanAisText(message.destination)))
                    values.add(Value("imo", message.iMONumber))
                    values.add(Value("design.dimensions", mapOf(
                        "bow" to message.bow, "stern" to message.stern,
                        "port" to message.port, "starboard" to message.starboard
                    )))
                }
                is AISMessage24 -> {
                    if (message.partNumber == 0) {
                        values.add(Value("name", cleanAisText(message.name)))
                    } else {
                        values.add(Value("navigation.callsign", cleanAisText(message.callSign)))
                        values.add(Value("design.type", mapOf("id" to message.typeOfShipAndCargoType)))
                        values.add(Value("design.dimensions", mapOf(
                            "bow" to message.bow, "stern" to message.stern,
                            "port" to message.port, "starboard" to message.starboard
                        )))
                    }
                }
                is AISMessage19 -> {
                    values.add(Value("name", cleanAisText(message.name)))
                    values.add(Value("design.type", mapOf("id" to message.typeOfShipAndCargoType)))
                    values.add(Value("design.dimensions", mapOf(
                        "bow" to message.bow, "stern" to message.stern,
                        "port" to message.port, "starboard" to message.starboard
                    )))
                    addPositionValues(values, message)
                }
                is AISMessage21 -> {
                    values.add(Value("name", cleanAisText(message.name)))
                    // AtoN aid type 0-31 is not a ship/cargo type; shipping it as
                    // design.type would render the aid with a commercial vessel icon.
                    values.add(Value(PATH_AID_TYPE, message.aidType))
                    values.add(Value("design.dimensions", mapOf(
                        "bow" to message.bow, "stern" to message.stern,
                        "port" to message.port, "starboard" to message.starboard
                    )))
                    addPositionValues(values, message)
                }
                is AISMessage09 -> {
                    addPositionValues(values, message)
                    // AISMessage09 extends AISPositionInfo only, so addPositionValues
                    // ships neither SOG nor COG and the SAR aircraft's speed and
                    // course were silently dropped. SOG is raw knots with 1023 =
                    // not available; COG carries the 360-degree default when absent.
                    if (message.speedOverGround != 1023) {
                        val sogMs = message.speedOverGround * 0.514444
                        if (MarineStateConstants.isValidSpeed(sogMs)) {
                            values.add(Value("navigation.speedOverGround", sogMs))
                        }
                    }
                    if (message.courseOverGround < 360.0) {
                        values.add(Value("navigation.courseOverGroundTrue", Math.toRadians(message.courseOverGround)))
                    }
                    // 4095 is the M.1371-5 altitude-not-available sentinel
                    // (4094 = 4094 m or higher stays a real value); shipping
                    // it raw would publish a literal 4095 m on the Signal K
                    // bus. Mirrors the SOG/COG not-available gates above.
                    if (message.altitude != 4095) {
                        values.add(Value("navigation.position.altitude", message.altitude.toDouble()))
                    }
                }
                is AISMessage27 -> {
                    addPositionValues(values, message)
                    // Long-range (satellite) reports carry no timestamp, so
                    // the payload's position latency flag (0 = <5 s, 1 = >5 s)
                    // is the only freshness signal downstream consumers get.
                    values.add(Value(PATH_POSITION_LATENCY, message.positionLatency))
                }
                is AISPositionInfo -> {
                    addPositionValues(values, message)
                }
            }

            if (values.isEmpty()) return null

            return DeltaMessage(
                context = context,
                updates = listOf(
                    Update(
                        timestamp = net.osmand.plus.plugins.nautical.utils.TemporalUtils.now().toString(),
                        source = mapOf("label" to "ais-decoder"),
                        values = values
                    )
                )
            )
        } catch (e: Exception) {
            log.error("AIS decoding failed: ${e.message}")
            return null
        }
    }

    /**
     * Returns the complete AIS message for the given sentence, or null while
     * fragments of a multi-sentence message are still being collected. Single
     * sentence messages are decoded immediately.
     */
    private fun assembleMessage(s: AISSentence): AISMessage? {
        if (!s.isFragmented()) {
            return AISMessageFactory.instance?.create(s)
        }
        synchronized(pendingFragments) {
            val key = fragmentKey(s)
            if (s.isFirstFragment()) {
                // Start (or restart after a lost sequence) a new fragment buffer.
                pendingFragments[key] = mutableListOf(s)
                return null
            }
            val buffered = pendingFragments[key] ?: return null
            // Reject fragments that do not continue the buffered sequence: a
            // mid-fragment whose first fragment was lost, a retransmission, or
            // an interleaved message from another station. isPartOfMessage
            // demands the same total fragment count, a higher fragment number,
            // and matching radio channel / sequential message id, so a foreign
            // fragment can no longer poison an in-progress buffer. Residual
            // limitation: two stations transmitting on the same channel with
            // empty sequential ids remain indistinguishable at sentence level
            // (the sentence header carries no MMSI; M.1371-5 stations should
            // use distinct sequential message ids for interleaved messages).
            if (!buffered.last().isPartOfMessage(s)) return null
            buffered.add(s)
            if (!s.isLastFragment()) {
                return null
            }
            if (buffered.size != s.getNumberOfFragments()) {
                // A middle fragment was lost; AISMessageParser would reject
                // the gap anyway. Drop the incomplete buffer instead of
                // leaving a stale entry for this key.
                pendingFragments.remove(key)
                return null
            }
            pendingFragments.remove(key)
            return try {
                AISMessageFactory.instance?.create(*buffered.toTypedArray())
            } catch (e: Exception) {
                log.error("AIS fragment assembly failed: ${e.message}")
                null
            }
        }
    }

    private fun fragmentKey(s: AISSentence): String {
        val messageId = s.getMessageId() ?: ""
        return if (messageId.isNotEmpty()) "id:$messageId" else "ch:${s.getRadioChannel() ?: ""}"
    }

    /**
     * NMEA 0183 checksum gate (XOR of every char between the start flag and
     * '*'). Mirrors NmeaSentenceParser.validateChecksum exactly: a present
     * checksum must match, a missing one is allowed only when the user opted
     * into NAUTICAL_ALLOW_UNCHECKSUMMED_NMEA (default strict, same as the
     * GNSS route), and when the plugin is not initialized (unit tests) a
     * missing checksum is accepted so fixtures without one still decode.
     */
    private fun hasValidChecksum(sentence: String): Boolean {
        val star = sentence.indexOf('*')
        if (star < 1) return allowUnchecksummed()
        val content = sentence.substring(1, star)
        val provided = sentence.substring(star + 1).trim()
        if (provided.isEmpty()) return allowUnchecksummed()
        return try {
            var calculated = 0
            for (char in content) {
                calculated = calculated xor char.code
            }
            calculated == provided.toInt(16)
        } catch (_: Exception) {
            false
        }
    }

    private fun allowUnchecksummed(): Boolean {
        val app = NauticalPlugin.getInstance()?.application ?: return true
        return if (app.settings.NAUTICAL_ALLOW_UNCHECKSUMMED_NMEA.get()) {
            true
        } else {
            log.warn("Dropped unchecksummed AIS sentence (strict mode)")
            false
        }
    }

    private fun addPositionValues(values: MutableList<Value>, message: AISPositionInfo) {
        // Position accuracy flag: false = low accuracy (>10 m). Every position
        // message (types 1-3, 9, 18, 19, 21, 27) carries the bit, so it ships
        // for all of them; the shared read-only AisObject has no field for it,
        // so the manager keeps it in the plugin-side AisExtras.
        values.add(Value(PATH_POSITION_ACCURACY, message.isAccurate))

        if (message.hasLatitude() && message.hasLongitude()) {
            val lat = message.latitudeInDegrees
            val lon = message.longitudeInDegrees
            if (MarineStateConstants.isValidLat(lat) && MarineStateConstants.isValidLon(lon)) {
                values.add(Value("navigation.position", mapOf("latitude" to lat, "longitude" to lon)))
            }
        }

        if (message is AISPositionReportB) {
            if (message.hasSpeedOverGround()) {
                val sogMs = message.speedOverGround * 0.514444
                if (MarineStateConstants.isValidSpeed(sogMs)) {
                    values.add(Value("navigation.speedOverGround", sogMs))
                }
            }
            if (message.hasCourseOverGround()) {
                values.add(Value("navigation.courseOverGroundTrue", Math.toRadians(message.courseOverGround)))
            }
            if (message.hasTrueHeading()) {
                val hdg = message.trueHeading
                if (hdg < 360) {
                    values.add(Value("navigation.headingTrue", Math.toRadians(hdg.toDouble())))
                }
            }
            if (message is AISPositionReport) {
                if (message.hasRateOfTurn()) {
                    // ROT arrives in degrees per minute; Signal K's
                    // navigation.rateOfTurn convention is radians per second.
                    values.add(Value(PATH_RATE_OF_TURN, Math.toRadians(message.rateOfTurn) / 60.0))
                }
                val navStatus = message.navigationalStatus
                if (navStatus in 0..14) {
                    values.add(Value("navigation.state", when (navStatus) {
                        0 -> "under way using engine"
                        1 -> "at anchor"
                        2 -> "not under command"
                        3 -> "restricted manoeuverability"
                        4 -> "constrained by her draught"
                        5 -> "moored"
                        6 -> "aground"
                        7 -> "engaged in fishing"
                        8 -> "under way sailing"
                        // M.1371-5 table 45 names the towing/pushing and
                        // AIS-SART codes; the manager reverse-maps these back
                        // to the int so the details dialog shows the real
                        // status instead of a stale one.
                        11 -> "power-driven vessel towing astern"
                        12 -> "power-driven vessel pushing ahead or towing alongside"
                        14 -> "ais-sart active"
                        // 9/10/13 are reserved in M.1371-5 (HSC/WIG/future);
                        // "unknown" keeps the last known status downstream.
                        else -> "unknown"
                    }))
                }
            }
        }
    }
}
