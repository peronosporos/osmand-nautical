package net.osmand.plus.plugins.nautical.engine

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.osmand.PlatformUtil
import net.osmand.data.LatLon
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.network.DeltaMessage
import net.osmand.plus.plugins.nautical.network.SignalKCourse
import net.osmand.plus.plugins.nautical.utils.TemporalUtils
import net.osmand.shared.aistracker.AisObject
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

class SignalKDeltaParser(
    private val app: OsmandApplication,
    private val dataBroker: SignalKDataBroker,
    private val historyManager: SignalKHistoryManager,
    private val routeTracker: SignalKRouteTracker,
    private val sessionManager: SignalKSessionManager,
    private val resourceManager: SignalKResourceManager,
    private val engineScope: CoroutineScope,
    private val routeStepListeners: CopyOnWriteArraySet<() -> Unit>,
    private val aisListenerProvider: () -> (((AisObject) -> Unit)?),
    private val waypointAdvanceListener: ((WaypointAdvanceEvent) -> Unit)? = null
) {
    private val log = PlatformUtil.getLog(SignalKDeltaParser::class.java)

    suspend fun processJsonMessage(
        jsonMessage: String,
        initialState: MarineState,
        onSelfIdentity: (String) -> Unit
    ): Pair<MarineState, Boolean> {
        // org.json tree parsing instead of android.util.JsonReader streaming:
        // the reader is an Android framework class that silently no-ops on a
        // plain JVM, while org.json behaves identically on device and in JVM
        // unit tests (where a real org.json artifact replaces the stub).
        var currentState = initialState
        var stateChanged = false
        try {
            val root = JSONObject(jsonMessage)
            var context: String? = null

            val names = root.keys()
            while (names.hasNext()) {
                val name = names.next()
                when (name) {
                    "self" -> {
                        val self = root.optString(name)
                        if (self.isNotEmpty()) onSelfIdentity(self)
                    }
                    "context" -> context = root.optString(name)
                    "updates" -> {
                        val res = processUpdates(root.optJSONArray(name), context ?: "vessels.self", currentState)
                        currentState = res.first
                        if (res.second) stateChanged = true
                    }
                    else -> {
                        // Unknown top level members are ignored, same as the
                        // previous skipValue behavior.
                    }
                }
            }
        } catch (e: Exception) {
            val preview = if (jsonMessage.length > 100) jsonMessage.substring(0, 100) + "..." else jsonMessage
            log.error("Json parsing error: ${e.message}. Snippet: $preview", e)
        }
        return Pair(currentState, stateChanged)
    }

    /**
     * E87 (EB3-05): reconstructs the multiplexer-forwarded sentence WITHOUT
     * inventing a talker. The pre-E87 code hard-coded "$II" whenever a delta's
     * source.sentence was a bare type ("MWV"): per the Signal K delta schema,
     * source.sentence is the bare sentence TYPE, and the talker, when the
     * source declares one, travels in source.talker - so "$II" fed the
     * multiplexer, the talker arbitration, the sentence-quality counters and
     * the replay recorder a sentence the source never sent. Rules, most
     * specific first: a raw sentence is forwarded verbatim; a sentence that
     * already carries its $/! delimiter is forwarded verbatim; a sentence
     * with no payload (no comma) is never forwardable; a talker-bearing
     * source plus a "TYPE,payload" sentence reconstructs "$" + talker +
     * sentence (the source's own declaration); a sentence whose first field
     * is already "talker+type" (5+ chars, e.g. "GPRMC,...") reconstructs
     * "$" + sentence - or "!" + sentence for AIVDM/AIVDO frames; everything
     * else (a payload whose talker is not recoverable) is NOT forwarded - an
     * invented talker is garbage for arbitration, the counters and the
     * recorder, and the delta's values are parsed directly from the values
     * array regardless.
     */
    private fun forwardedSentence(sentence: String?, raw: String, talker: String?): String? {
        if (raw.isNotEmpty()) return raw
        if (sentence.isNullOrEmpty()) return null
        if (sentence.startsWith("$") || sentence.startsWith("!")) return sentence
        if (!sentence.contains(",")) return null
        val firstField = sentence.substringBefore(",")
        return when {
            talker != null && talker.length == 2 && firstField.length == 3 ->
                "\$" + talker + sentence
            firstField.length >= 5 ->
                if (firstField == "AIVDM" || firstField == "AIVDO") "!$sentence" else "\$sentence"
            else -> null
        }
    }

    private suspend fun processUpdates(
        updatesArray: JSONArray?,
        context: String,
        initialState: MarineState
    ): Pair<MarineState, Boolean> {
        if (updatesArray == null) return Pair(initialState, false)
        val isSelf = isContextSelf(context, initialState)

        var currentState = initialState
        var stateUpdated = false

        for (i in 0 until updatesArray.length()) {
            val updateObj = updatesArray.optJSONObject(i) ?: continue

            val sourceObj = updateObj.optJSONObject("source")
            val timestampStr = updateObj.optString("timestamp", "")
            val updateTimestamp = if (timestampStr.isNotEmpty()) TemporalUtils.parseIso8601(timestampStr) else TemporalUtils.now()
            val sourceLabel = if (sourceObj != null) {
                sourceObj.optString("label", sourceObj.optString("src", sourceObj.toString()))
            } else {
                updateObj.optString("source")
            }

            // 1. Forward NMEA sentence updates to the NMEA Multiplexer
            // E87 (EB3-05): no invented talkers - see forwardedSentence for the rules.
            val sentence = sourceObj?.optString("sentence") ?: updateObj.optString("sentence")
            val raw = updateObj.optString("raw").ifEmpty { sourceObj?.optString("raw") ?: "" }
            val talker = sourceObj?.optString("talker")?.takeIf { it.isNotEmpty() }
            val rawSentence = forwardedSentence(sentence, raw, talker)

            if (rawSentence != null) {
                SailingDependencyContainer.nmeaMultiplexer?.processSentence(rawSentence)
            }

            // 3. Route AIS Contexts to AIS Manager
            if (isRemoteTargetContext(context) && !isSelf) {
                val aisManager = NauticalPlugin.getInstance()?.aisManager
                aisManager?.updateVessel(context, updateObj)
                aisManager?.resolveMmsiFromContext(context)?.let { mmsi ->
                    aisManager.getAisObject(mmsi)?.let { obj ->
                        aisListenerProvider()?.invoke(obj)
                    }
                }
            }

            // 2. Parse values Array when Present
            val values = updateObj.optJSONArray("values")

            if (values != null && isSelf) {
                for (j in 0 until values.length()) {
                    val valObj = values.getJSONObject(j)
                    val path = valObj.optString("path")
                    val value = valObj.opt("value")
                    if (path != null) {
                        val res = parseSelfValue(currentState, path, value, updateTimestamp, sourceLabel)
                        currentState = res.first
                        if (res.second) stateUpdated = true
                    }
                }
            } else if (isSelf) {
                // Parse decomposed keys directly in the update object
                val res = parseDecomposedUpdateObject(currentState, updateObj, updateTimestamp, sourceLabel)
                currentState = res.first
                if (res.second) stateUpdated = true
            }

            // Handle meta
            val meta = updateObj.optJSONArray("meta")
            if (meta != null && isSelf) {
                currentState = processMetaBatch(meta, currentState)
                stateUpdated = true
            }
        }

        return Pair(currentState, stateUpdated)
    }

    fun processDeltaUpdates(
        delta: DeltaMessage,
        context: String,
        onFinalizeAndNotify: (MarineState) -> Unit
    ) {
        val initialState = dataBroker.marineState.value
        val isSelf = isContextSelf(context, initialState)

        val updates = delta.updates ?: return
        var currentState = initialState
        var stateUpdated = false

        val aisManager = NauticalPlugin.getInstance()?.aisManager
        val routeToAis = isRemoteTargetContext(context) && !isSelf

        for (update in updates) {
            val updateTimestamp = update.timestamp?.let { it ->
                TemporalUtils.parseIso8601(it).takeIf { it > 0 }
            } ?: TemporalUtils.now()
            val updateSource = update.source?.get("label")?.toString()

            // E87 (EB3-05): no invented talkers - see forwardedSentence for the rules.
            val sentence = update.source?.get("sentence")?.toString() ?: update.source?.get("raw")?.toString()
            val talker = update.source?.get("talker")?.toString()?.takeIf { it.isNotEmpty() }
            val fullSentence = forwardedSentence(sentence, "", talker)
            if (fullSentence != null) {
                SailingDependencyContainer.nmeaMultiplexer?.processSentence(fullSentence)
            }

            if (routeToAis && aisManager != null) {
                val updateObj = JSONObject()
                updateObj.put("timestamp", update.timestamp)
                val valuesArr = JSONArray()
                update.values?.forEach { v ->
                    val vObj = JSONObject()
                    vObj.put("path", v.path)
                    vObj.put("value", v.value)
                    valuesArr.put(vObj)
                }
                updateObj.put("values", valuesArr)
                aisManager.updateVessel(context, updateObj)

                aisManager.resolveMmsiFromContext(context)?.let { mmsi ->
                    aisManager.getAisObject(mmsi)?.let { obj ->
                        aisListenerProvider()?.invoke(obj)
                    }
                }
                continue
            }

            val values = update.values
            if (values != null && isSelf) {
                for (v in values) {
                    val path = v.path ?: continue
                    val value = v.value

                    val res = parseSelfValue(currentState, path, value, updateTimestamp, updateSource)
                    currentState = res.first
                    if (res.second) stateUpdated = true
                }
            }
        }

        if (isSelf && stateUpdated) {
            onFinalizeAndNotify(currentState)
        }
    }

    private fun parseDecomposedUpdateObject(
        s: MarineState,
        updateObj: JSONObject,
        updateTimestamp: Long,
        sourceLabel: String?
    ): Pair<MarineState, Boolean> {
        var currentState = s
        var updated = false

        val nestedValueObj = updateObj.optJSONObject("value")
        val targetObj = nestedValueObj ?: updateObj

        var lat: Double? = null
        var lon: Double? = null

        val keys = targetObj.keys()
        val ignoredKeys = setOf("source", "timestamp", "raw", "sentence", "meta", "\$schema", "context", "values")

        while (keys.hasNext()) {
            val key = keys.next()
            if (ignoredKeys.contains(key)) continue

            val value = targetObj.opt(key) ?: continue

            when (key.lowercase(Locale.US)) {
                "latitude", "lat" -> {
                    (value as? Number)?.toDouble()?.let { lat = it }
                    continue
                }
                "longitude", "lon", "lng" -> {
                    (value as? Number)?.toDouble()?.let { lon = it }
                    continue
                }
                "position", "pos", "location" -> {
                    if (value is JSONObject) {
                        val pLat = value.optDouble("latitude", Double.NaN)
                        val pLon = value.optDouble("longitude", Double.NaN)
                        if (!pLat.isNaN() && !pLon.isNaN()) {
                            val res = parseSelfValue(currentState, SignalKPaths.NAV_POSITION, mapOf("latitude" to pLat, "longitude" to pLon), updateTimestamp, sourceLabel)
                            currentState = res.first
                            if (res.second) updated = true
                        }
                    }
                    continue
                }
            }

            val path = mapDecomposedKeyToPath(key)
            if (path != null) {
                val res = parseSelfValue(currentState, path, value, updateTimestamp, sourceLabel)
                currentState = res.first
                if (res.second) updated = true
            } else if (key.contains(".")) {
                val res = parseSelfValue(currentState, key, value, updateTimestamp, sourceLabel)
                currentState = res.first
                if (res.second) updated = true
            }
        }

        if (lat != null && lon != null) {
            val res = parseSelfValue(currentState, SignalKPaths.NAV_POSITION, mapOf("latitude" to lat!!, "longitude" to lon!!), updateTimestamp, sourceLabel)
            currentState = res.first
            if (res.second) updated = true
        }

        return Pair(currentState, updated)
    }

    private fun mapDecomposedKeyToPath(key: String): String? {
        return when (key.lowercase(Locale.US)) {
            "sog", "speedoverground", "speed_over_ground" -> SignalKPaths.NAV_SPEED_OVER_GROUND
            "stw", "speedthroughwater", "speed_through_water" -> SignalKPaths.NAV_SPEED_THROUGH_WATER
            "cog", "cogtrue", "courseoverground", "course_over_ground", "courseovergroundtrue" -> SignalKPaths.NAV_COURSE_OVER_GROUND
            "cogmagnetic", "courseovergroundmagnetic" -> "navigation.courseOverGroundMagnetic"
            "heading", "headingtrue", "hdg", "hdt", "heading_true" -> SignalKPaths.NAV_HEADING_TRUE
            "headingmagnetic", "heading_mag", "heading_magnetic", "hdm" -> SignalKPaths.NAV_HEADING_MAG
            "depth", "depthbelowtransducer", "depth_below_transducer", "dbt" -> SignalKPaths.ENV_DEPTH_BELOW_TRANSDUCER
            "depthbelowkeel", "depth_below_keel", "dbk" -> SignalKPaths.ENV_DEPTH_BELOW_KEEL
            "depthbelowsurface", "depth_below_surface", "dbs" -> SignalKPaths.ENV_DEPTH_SURFACE_TO_TRANSDUCER
            "windspeed", "windspeedapparent", "wind_speed_apparent", "aws" -> SignalKPaths.ENV_WIND_SPEED_APPARENT
            "windangle", "windangleapparent", "wind_angle_apparent", "awa" -> SignalKPaths.ENV_WIND_ANGLE_APPARENT
            "windspeedtrue", "wind_speed_true", "tws" -> SignalKPaths.ENV_WIND_SPEED_TRUE
            "windangletrue", "wind_angle_true", "truewindangle", "twa" -> SignalKPaths.ENV_WIND_ANGLE_TRUE
            "winddirectiontrue", "wind_direction_true", "twd" -> SignalKPaths.ENV_WIND_DIRECTION_TRUE
            "rudderangle", "rudder_angle", "rudder" -> SignalKPaths.STEERING_RUDDER_ANGLE
            "watertemperature", "water_temperature", "watertemp" -> SignalKPaths.ENV_WATER_TEMP
            "outsidetemperature", "outside_temperature", "airtemp", "air_temperature" -> SignalKPaths.ENV_OUTSIDE_TEMP
            "outsidepressure", "outside_pressure", "pressure", "barometer" -> SignalKPaths.ENV_OUTSIDE_PRESSURE
            "outsidehumidity", "outside_humidity", "humidity" -> SignalKPaths.ENV_OUTSIDE_HUMIDITY
            "magneticvariation", "magnetic_variation", "magvar" -> SignalKPaths.NAV_MAG_VARIATION
            "rateofturn", "rate_of_turn", "rot" -> SignalKPaths.NAV_RATE_OF_TURN
            "roll" -> "navigation.attitude.roll"
            "pitch" -> "navigation.attitude.pitch"
            "yaw" -> "navigation.attitude.yaw"
            "leeway" -> "performance.leeway"
            "drift" -> SignalKPaths.NAV_DRIFT
            "settrue", "set_true", "set" -> SignalKPaths.NAV_SET_TRUE
            else -> null
        }
    }

    /**
     * E77 (Signal K context-family compatibility): remote-target deltas are
     * dispatched to the AIS manager for every Signal K remote context family
     * the manager already knows how to type (NauticalAisManager.updateVessel
     * maps the context prefix: sar -> 14, aircraft -> 9, atons -> 21, else a
     * default vessel), not only vessels.*:
     *  - sar.urn:mrn:imo:mmsi:<caller> - the Search-and-Rescue context DSC
     *    plugins (sailingnaturali/signalk-dsc) emit for DISTRESS callers,
     *    so the distress position becomes a chart target instead of
     *    vanishing and the notification manager's rescue-locate finds the
     *    caller by MMSI.
     *  - targets.<source>:<id> - the server's sensor-targets convention
     *    that detection plugins (SkipperDon/signalk-forward-watch)
     *    publish; each detected object renders like the fake-AIS vessels
     *    the same plugin can emit.
     *  - aircraft.* / atons.* - the remaining Signal K remote context
     *    families.
     */
    private fun isRemoteTargetContext(context: String): Boolean {
        return context.startsWith("vessels.") || context.startsWith("sar.") ||
            context.startsWith("aircraft.") || context.startsWith("atons.") ||
            context.startsWith("targets.")
    }

    private fun isContextSelf(context: String, currentState: MarineState): Boolean {
        if (context == "vessels.self" || context.isEmpty() || context == "self") {
            return true
        }
        val trueSelf = sessionManager.trueSelfContext
        if (trueSelf.isNotEmpty() && (context == trueSelf || context == "vessels.$trueSelf")) {
            return true
        }
        val mmsi = currentState.vesselMmsi
        if (mmsi != null && (context == "vessels.urn:mrn:imo:mmsi:$mmsi" || context == "vessels.$mmsi" || context == "vessels.mmsi:$mmsi")) {
            return true
        }
        val uuid = currentState.vesselUuid
        if (uuid != null && (context == "vessels.urn:mrn:signalk:uuid:$uuid" || context == "vessels.$uuid" || context == uuid)) {
            return true
        }
        return false
    }

    private fun processMetaBatch(metaArray: JSONArray, s: MarineState): MarineState {
        val currentMeta = s.pathMeta.toMutableMap()
        for (i in 0 until metaArray.length()) {
            val entry = metaArray.optJSONObject(i) ?: continue
            val path = entry.optString("path")
            val value = entry.optJSONObject("value")
            if (path.isNotEmpty() && value != null) {
                val metaMap = mutableMapOf<String, Any>()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    metaMap[key] = value.get(key)
                }
                currentMeta[path] = metaMap
            }
        }
        return s.copy(pathMeta = currentMeta)
    }

    /**
     * Parses a single SignalK value for the self vessel. The per-path timestamp is only
     * recorded when the value is actually accepted, so malformed updates do not mask
     * staleness checks with a fresh timestamp.
     */
    fun parseSelfValue(s: MarineState, path: String, valueObj: Any?, now: Long, source: String?): Pair<MarineState, Boolean> {
        val stateWithTs = s
        val outcome = when (path) {
            SignalKPaths.ENV_DEPTH_BELOW_TRANSDUCER -> processDepthBelowTransducer(s, valueObj, now)
            SignalKPaths.NAV_HEADING_TRUE -> processHeadingTrue(s, valueObj, now)
            SignalKPaths.NAV_HEADING_MAG -> processHeadingMag(s, valueObj, now)
            SignalKPaths.NAV_SPEED_OVER_GROUND -> processSog(s, valueObj, now)
            SignalKPaths.NAV_SPEED_THROUGH_WATER -> processStw(s, valueObj, now)
            SignalKPaths.ENV_WIND_ANGLE_APPARENT -> processWindAngleApparent(s, valueObj, now)
            SignalKPaths.ENV_WIND_SPEED_APPARENT -> processWindSpeedApparent(s, valueObj, now)
            SignalKPaths.NAV_POSITION -> {
                var lat: Double? = null
                var lon: Double? = null
                if (valueObj is Map<*, *>) {
                    lat = (valueObj["latitude"] as? Number)?.toDouble()
                    lon = (valueObj["longitude"] as? Number)?.toDouble()
                } else if (valueObj is JSONObject) {
                    lat = valueObj.optDouble("latitude", Double.NaN).takeIf { !it.isNaN() }
                    lon = valueObj.optDouble("longitude", Double.NaN).takeIf { !it.isNaN() }
                }
                if (lat != null && lon != null && MarineStateConstants.isValidLat(lat) && MarineStateConstants.isValidLon(lon)) {
                    routeTracker.updateFollowingState(lat, lon, null) { event ->
                        waypointAdvanceListener?.invoke(event)
                        routeStepListeners.forEach { it.invoke() }
                    }
                    historyManager.addTrajectoryPoint(lat, lon)
                    // A genuine Signal K position clears the device-GPS fallback
                    // marker; SignalKLocationManager gates GPS suspension on it.
                    Pair(stateWithTs.copy(latitude = lat, longitude = lon, timeOfPositionFix = now, isInternalSensorFallback = false), true)
                } else {
                    Pair(stateWithTs, false)
                }
            }
            SignalKPaths.NAV_MAG_VARIATION -> {
                val v = (valueObj as? Number)?.toDouble() ?: Double.NaN
                if (!v.isNaN()) {
                    Pair(stateWithTs.copy(magneticVariation = v), true)
                } else Pair(stateWithTs, false)
            }
            SignalKPaths.COMM_CALLSIGN_VHF -> {
                // Signal K spec (schemas/groups/communication.json): the VHF callsign
                // lives under communication.callsignVhf; the nonstandard
                // navigation.callsign key remains supported below for older senders.
                val callSign = valueObj?.toString() ?: ""
                if (callSign.isNotEmpty()) {
                    Pair(stateWithTs.copy(vesselCallSign = callSign), true)
                } else Pair(stateWithTs, false)
            }
            SignalKPaths.NAV_GNSS_PREFIX + "antennaAltitude", "navigation.position.altitude" -> {
                val v = (valueObj as? Number)?.toDouble() ?: Double.NaN
                if (!v.isNaN()) {
                    Pair(stateWithTs.copy(altitude = v), true)
                } else Pair(stateWithTs, false)
            }
            SignalKPaths.NAV_GNSS_PREFIX + "horizontalDilution" -> {
                val v = (valueObj as? Number)?.toDouble() ?: Double.NaN
                if (!v.isNaN()) {
                    val currentGnss = stateWithTs.gnss ?: GnssState()
                    Pair(stateWithTs.copy(gnss = currentGnss.copy(horizontalDilution = v)), true)
                } else Pair(stateWithTs, false)
            }
            SignalKPaths.NAV_GNSS_PREFIX + "satellites" -> {
                val v = (valueObj as? Number)?.toInt() ?: -1
                if (v >= 0) {
                    val currentGnss = stateWithTs.gnss ?: GnssState()
                    Pair(stateWithTs.copy(gnss = currentGnss.copy(satellites = v)), true)
                } else Pair(stateWithTs, false)
            }
            SignalKPaths.NAV_COURSE_OVER_GROUND -> {
                val v = (valueObj as? Number)?.toDouble() ?: Double.NaN
                if (!v.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(v, now))
                    Pair(stateWithTs.copy(courseOverGroundTrue = v), true)
                } else Pair(stateWithTs, false)
            }
            else -> {
                when {
                    path.startsWith("propulsion.") || path.startsWith("electrical.") || path.startsWith("tanks.") ->
                        parseSystemValue(stateWithTs, path, valueObj, now)
                    path.startsWith("navigation.") -> parseNavigationValue(stateWithTs, path, valueObj, now)
                    path.startsWith("performance.") -> parsePerformanceValue(stateWithTs, path, valueObj, now)
                    path.startsWith("steering.sails.") || path.startsWith("sails.") -> parseSailsValue(stateWithTs, path, valueObj, now)
                    path.startsWith("steering.") -> parseAutopilotValue(stateWithTs, path, valueObj, now)
                    path.startsWith("environment.") -> parseEnvironmentValue(stateWithTs, path, valueObj, now)
                    path.startsWith("resources.") -> {
                        engineScope.launch { resourceManager.refreshAll() }
                        Pair(stateWithTs, false)
                    }
                    else -> {
                        val res = parseTelemetryValue(stateWithTs, path, valueObj, now)
                        if (res.second) res else parseOtherValue(stateWithTs, path, valueObj, source)
                    }
                }
            }
        }
        return if (outcome.second) {
            val newTimestamps = outcome.first.timestamps.toMutableMap()
            newTimestamps[path] = now
            Pair(outcome.first.copy(timestamps = newTimestamps), true)
        } else outcome
    }

    private fun processDepthBelowTransducer(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (MarineStateConstants.isValidDepth(value)) {
            val buffer = historyManager.getBuffer(SignalKPaths.ENV_DEPTH_BELOW_TRANSDUCER)
            buffer.add(Pair(value, now))
            val smoothedValue = buffer.getAverage { it.first }
            val state = dataBroker.applyDepthUpdate(s, smoothedValue, now)
            Pair(state, true)
        } else Pair(s, false)
    }

    private fun processHeadingTrue(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (!value.isNaN()) {
            historyManager.getBuffer(SignalKPaths.NAV_HEADING_TRUE).add(Pair(value, now))
            val state = dataBroker.applyHeadingTrueUpdate(s, value, now)
            Pair(state.copy(timeOfHeadingFix = now), true)
        } else Pair(s, false)
    }

    private fun processHeadingMag(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (!value.isNaN()) {
            historyManager.getBuffer(SignalKPaths.NAV_HEADING_MAG).add(Pair(value, now))
            val state = dataBroker.applyHeadingMagneticUpdate(s, value, now)
            Pair(state.copy(timeOfHeadingFix = now), true)
        } else Pair(s, false)
    }

    private fun processSog(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (MarineStateConstants.isValidSpeed(value)) {
            historyManager.getBuffer(SignalKPaths.NAV_SPEED_OVER_GROUND).add(Pair(value, now))
            val state = dataBroker.applySpeedOverGroundUpdate(s, value, now)
            Pair(state.copy(timeOfSogFix = now), true)
        } else Pair(s, false)
    }

    private fun processStw(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (MarineStateConstants.isValidSpeed(value)) {
            historyManager.getBuffer(SignalKPaths.NAV_SPEED_THROUGH_WATER).add(Pair(value, now))
            val state = dataBroker.applySpeedThroughWaterUpdate(s, value, now)
            Pair(state.copy(timeOfStwFix = now), true)
        } else Pair(s, false)
    }

    private fun processWindAngleApparent(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (!value.isNaN()) {
            historyManager.getBuffer(SignalKPaths.ENV_WIND_ANGLE_APPARENT).add(Pair(value, now))
            val filter = SailingDependencyContainer.environmentalFilterService
            val correctedValue = filter?.correctWindAngle(value, s.roll ?: 0.0, s.pitch ?: 0.0) ?: value
            val normalized = (correctedValue + 2 * Math.PI) % (2 * Math.PI)
            val state = dataBroker.applyWindAngleApparentUpdate(s, normalized, now)
            Pair(state, true)
        } else Pair(s, false)
    }

    private fun processWindSpeedApparent(s: MarineState, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        return if (MarineStateConstants.isValidWindSpeed(value)) {
            historyManager.getBuffer(SignalKPaths.ENV_WIND_SPEED_APPARENT).add(Pair(value, now))
            val filter = SailingDependencyContainer.environmentalFilterService
            val correctedValue = filter?.correctWindSpeed(value, s.pitch ?: 0.0) ?: value
            val state = dataBroker.applyWindSpeedApparentUpdate(s, correctedValue, now)
            Pair(state, true)
        } else Pair(s, false)
    }

    private fun parseNavigationValue(s: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN

        when (path) {
            SignalKPaths.NAV_RATE_OF_TURN -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(rateOfTurn = value, timeOfRotFix = now)
                    updated = true
                }
            }
            SignalKPaths.NAV_ATTITUDE -> {
                if (valueObj is JSONObject) {
                    val roll = valueObj.optDouble("roll", Double.NaN)
                    val pitch = valueObj.optDouble("pitch", Double.NaN)
                    val yaw = valueObj.optDouble("yaw", Double.NaN)

                    state = state.copy(
                        yaw = if (yaw.isNaN()) state.yaw else yaw
                    )

                    if (!roll.isNaN()) {
                        historyManager.getBuffer(SignalKPaths.NAV_ATTITUDE + ".roll").add(Pair(roll, now))
                        state = dataBroker.applyRollUpdate(state, roll, now)
                    }
                    if (!pitch.isNaN()) {
                        historyManager.getBuffer(SignalKPaths.NAV_ATTITUDE + ".pitch").add(Pair(pitch, now))
                        state = dataBroker.applyPitchUpdate(state, pitch, now)
                    }
                    updated = true
                }
            }
            SignalKPaths.NAV_CLOSEST_APPROACH -> {
                if (valueObj is JSONObject) {
                    val cpa = valueObj.optDouble("cpa", Double.NaN)
                    val tcpa = valueObj.optDouble("tcpa", Double.NaN)
                    val name = valueObj.optString("name", app.getString(R.string.nautical_unknown_vessel))
                    if (!cpa.isNaN() && !tcpa.isNaN()) {
                        val cpaNm = SignalKUnitConverter.metersToNm(cpa)
                        state = state.copy(cpa = cpaNm, tcpa = tcpa, threatName = name)
                        updated = true
                    }
                }
            }
            SignalKPaths.NAV_COURSE_NEXT_POINT -> {
                if (valueObj is JSONObject) {
                    try {
                        val course = Gson().fromJson(valueObj.toString(), SignalKCourse::class.java)
                        routeTracker.processCourseObject(course) { nextPt ->
                            state = state.copy(serverNextPoint = LatLon(nextPt.latitude, nextPt.longitude))
                            updated = true
                        }
                    } catch (e: Exception) {
                        log?.error("Failed to parse course object: ${e.message}")
                    }
                }
            }
            SignalKPaths.FORWARD_WATCH_DETECTIONS -> {
                if (valueObj is JSONArray) {
                    val hazards = mutableListOf<ForwardHazard>()
                    for (i in 0 until valueObj.length()) {
                        val hObj = valueObj.optJSONObject(i) ?: continue
                        val id = hObj.optString("id", "")
                        val name = hObj.optString("name", app.getString(R.string.nautical_obstacle))
                        // Missing distance/bearing must not surface as a fabricated "hazard at 0 m / 000 deg".
                        val dist = hObj.optDouble("distance", Double.NaN)
                        val bear = hObj.optDouble("bearing", Double.NaN)
                        val severity = when (hObj.optString("severity", "normal")) {
                            "alert" -> NotificationState.ALERT
                            "warn" -> NotificationState.WARN
                            "alarm" -> NotificationState.ALARM
                            "emergency" -> NotificationState.EMERGENCY
                            else -> NotificationState.NORMAL
                        }
                        if (dist.isNaN()) continue // unverifiable hazard entry; do not alarm with invented proximity
                        val pos = hObj.optJSONObject("position")
                        val latLon = if (pos != null) {
                            val lat = pos.optDouble("latitude", Double.NaN)
                            val lon = pos.optDouble("longitude", Double.NaN)
                            if (MarineStateConstants.isValidLat(lat) && MarineStateConstants.isValidLon(lon)) lat to lon else null
                        } else null
                        hazards.add(ForwardHazard(id, name, dist, bear, severity, latLon))
                    }
                    state = state.copy(forwardHazards = hazards)
                    NauticalPlugin.getInstance()?.safetyManager?.updateForwardHazards(hazards)
                    updated = true
                }
            }
            "navigation.course" -> {
                if (valueObj is JSONObject) {
                    val nextPoint = valueObj.optJSONObject("nextPoint")
                    if (nextPoint != null) {
                        val pos = nextPoint.optJSONObject("position")
                        if (pos != null) {
                            val lat = pos.optDouble("latitude", Double.NaN)
                            val lon = pos.optDouble("longitude", Double.NaN)
                            if (MarineStateConstants.isValidLat(lat) && MarineStateConstants.isValidLon(lon)) {
                                val oldPoint = state.serverNextPoint
                                val newPoint = LatLon(lat, lon)
                                if (oldPoint != newPoint) {
                                    state = state.copy(serverNextPoint = newPoint)
                                    engineScope.launch(Dispatchers.Main) {
                                        routeStepListeners.forEach { it.invoke() }
                                    }
                                    updated = true
                                }
                            }
                        }
                    } else if (valueObj.has("nextPoint")) {
                        state = state.copy(serverNextPoint = null)
                        updated = true
                    }
                    val arrivalCircle = valueObj.optDouble("arrivalCircle", Double.NaN)
                    if (!arrivalCircle.isNaN()) routeTracker.arrivalRadiusMeters = arrivalCircle
                    
                    val activeRoute = valueObj.optJSONObject("activeRoute")
                    val hasActiveRoute = activeRoute != null && !activeRoute.isNull("href")
                    val hasNextPoint = nextPoint != null
                    routeTracker.isFollowingRoute = hasActiveRoute || hasNextPoint
                } else if (valueObj == null) {
                    routeTracker.isFollowingRoute = false
                    state = state.copy(serverNextPoint = null)
                    updated = true
                }
            }
            SignalKPaths.NAV_DATETIME_MOON_PHASE -> {
                if (!value.isNaN()) {
                    state = state.copy(moonPhase = value)
                    updated = true
                }
            }
            SignalKPaths.NAV_DATETIME_MOON_ILLUMINATION -> {
                if (!value.isNaN()) {
                    state = state.copy(moonIllumination = value)
                    updated = true
                }
            }
            SignalKPaths.NAV_DATETIME_SUNRISE -> {
                val sunrise = valueObj?.toString()
                if (!sunrise.isNullOrEmpty()) {
                    state = state.copy(sunrise = sunrise)
                    updated = true
                }
            }
            SignalKPaths.NAV_DATETIME_SUNSET -> {
                val sunset = valueObj?.toString()
                if (!sunset.isNullOrEmpty()) {
                    state = state.copy(sunset = sunset)
                    updated = true
                }
            }
            SignalKPaths.NAV_COURSE_RHUMB_LINE_NEXT_POINT_BEARING -> {
                if (!value.isNaN()) {
                    state = state.copy(rhumbLineBearing = value)
                    updated = true
                }
            }
            SignalKPaths.NAV_COURSE_RHUMB_LINE_NEXT_POINT_DISTANCE -> {
                if (!value.isNaN()) {
                    state = state.copy(rhumbLineDistance = value)
                    updated = true
                }
            }
            SignalKPaths.NAV_TWD -> {
                if (!value.isNaN()) {
                    state = state.copy(windDirectionTrue = value, timeOfWindFix = now)
                    historyManager.getBuffer(SignalKPaths.NAV_TWD).add(Pair(value, now))
                    updated = true
                }
            }
            SignalKPaths.NAV_ANCHOR_RODE_DEPLOYED -> {
                if (!value.isNaN()) {
                    state = state.copy(rodeDeployed = value)
                    updated = true
                }
            }
            SignalKPaths.NAV_CALLSIGN -> {
                val callSign = valueObj?.toString() ?: ""
                if (callSign.isNotEmpty()) {
                    state = state.copy(vesselCallSign = callSign)
                    updated = true
                }
            }
            SignalKPaths.NAV_DTW -> {
                if (!value.isNaN()) {
                    state = state.copy(distanceToWaypoint = value)
                    historyManager.getBuffer(path).add(Pair(value, now))
                    updated = true
                }
            }
            SignalKPaths.NAV_TTW -> {
                if (!value.isNaN()) {
                    state = state.copy(timeToWaypoint = value)
                    historyManager.getBuffer(path).add(Pair(value, now))
                    updated = true
                }
            }
            SignalKPaths.NAV_XTE, SignalKPaths.NAV_XTE_RHUMB, SignalKPaths.NAV_XTE_GC -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(crossTrackError = value, xteMeters = value)
                    updated = true
                }
            }
            SignalKPaths.NAV_FLAGS -> {
                val flagList = when (valueObj) {
                    is JSONArray -> {
                        (0 until valueObj.length()).mapNotNull { valueObj.optString(it) }
                    }

                    is List<*> -> {
                        valueObj.filterIsInstance<String>()
                    }

                    else -> emptyList()
                }
                state = state.copy(flags = flagList)
                updated = true
            }
            else -> {
                if (path.startsWith(SignalKPaths.NAV_GNSS_PREFIX)) {
                    val currentGnss = state.gnss ?: GnssState()
                    val newGnss = when {
                        path.endsWith(".method") -> currentGnss.copy(method = valueObj?.toString())
                        path.endsWith(".satellites") -> currentGnss.copy(satellites = (valueObj as? Number)?.toInt())
                        path.endsWith(".horizontalDilution") -> currentGnss.copy(horizontalDilution = value)
                        path.endsWith(".verticalDilution") -> currentGnss.copy(verticalDilution = value)
                        path.endsWith(".integrity") -> currentGnss.copy(integrity = valueObj?.toString())
                        else -> currentGnss
                    }
                    state = state.copy(gnss = newGnss)
                    updated = true
                } else if (path.startsWith(SignalKPaths.NAV_ANCHOR_PREFIX)) {
                    val currentAnchor = state.anchor ?: AnchorState()
                    val newAnchor = when {
                        path.endsWith(".state") -> currentAnchor.copy(state = valueObj?.toString())
                        path.endsWith(".maxDrift") -> currentAnchor.copy(maxDrift = value)
                        path.endsWith(".radius") -> currentAnchor.copy(radius = value)
                        path == SignalKPaths.NAV_ANCHOR_MAX_RADIUS || path.endsWith(".maxRadius") -> currentAnchor.copy(maxRadius = value)
                        path == SignalKPaths.NAV_ANCHOR_RODE_LENGTH || path.endsWith(".rodeLength") -> currentAnchor.copy(rodeLength = value)
                        path.endsWith(".selection") -> currentAnchor.copy(selection = valueObj?.toString())
                        path.endsWith(".position") -> {
                            if (valueObj is JSONObject) {
                                currentAnchor.copy(
                                    latitude = valueObj.optDouble("latitude", Double.NaN).takeIf { !it.isNaN() },
                                    longitude = valueObj.optDouble("longitude", Double.NaN).takeIf { !it.isNaN() }
                                )
                            } else currentAnchor
                        }
                        else -> currentAnchor
                    }
                    state = state.copy(anchor = newAnchor)
                    updated = true
                }
            }
        }
        return Pair(state, updated)
    }

    private fun parsePerformanceValue(s: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN

        when (path) {
            SignalKPaths.PERF_VMG -> {
                if (!value.isNaN()) {
                    state = state.copy(velocityMadeGood = value)
                    historyManager.getBuffer(SignalKPaths.PERF_VMG).add(Pair(value, now))
                    updated = true
                }
            }
            SignalKPaths.PERF_TACK_ANGLE -> {
                if (!value.isNaN()) {
                    state = state.copy(tackAngle = value)
                    updated = true
                }
            }
            SignalKPaths.PERF_WIND_SHIFT -> {
                if (!value.isNaN()) {
                    state = state.copy(windShift = value)
                    updated = true
                }
            }
            SignalKPaths.PERF_LAYLINES -> {
                if (valueObj is JSONObject) {
                    val port = valueObj.optJSONObject("portTackPoint")
                    val stbd = valueObj.optJSONObject("starboardTackPoint")
                    val target = valueObj.optJSONObject("targetWaypoint")
                    if (target != null) {
                        // Coordinates must arrive valid; a NaN component would fabricate a layline endpoint.
                        fun toLaylinePoint(it: JSONObject?): net.osmand.plus.plugins.nautical.laylines.engine.LatLon? {
                            val plat = it?.optDouble("latitude", Double.NaN) ?: Double.NaN
                            val plon = it?.optDouble("longitude", Double.NaN) ?: Double.NaN
                            return if (!plat.isNaN() && !plon.isNaN()) {
                                net.osmand.plus.plugins.nautical.laylines.engine.LatLon(plat, plon)
                            } else null
                        }
                        val targetPoint = toLaylinePoint(target)
                        if (targetPoint != null) {
                            val laylineData = net.osmand.plus.plugins.nautical.laylines.engine.LaylineData(
                                portTackPoint = toLaylinePoint(port),
                                starboardTackPoint = toLaylinePoint(stbd),
                                isFetchable = valueObj.optBoolean("isFetchable", true),
                                targetWaypoint = targetPoint
                            )
                            state = state.copy(serverLaylines = laylineData)
                            updated = true
                        }
                    }
                }
            }
            SignalKPaths.PERF_POLAR_RATIO -> {
                if (!value.isNaN()) {
                    state = state.copy(polarSpeedRatio = value)
                    historyManager.getBuffer(SignalKPaths.PERF_POLAR_RATIO).add(Pair(value, now))
                    updated = true
                }
            }
            "performance.recordingStability" -> {
                state = state.copy(recordingStability = valueObj as? Boolean ?: (valueObj?.toString() == "true"))
                updated = true
            }
            "performance.recordingPointCount" -> {
                state = state.copy(recordingPointCount = (valueObj as? Number)?.toInt() ?: 0)
                updated = true
            }
            SignalKPaths.PERF_TARGET_SPEED, "performance.polarSpeed" -> {
                if (MarineStateConstants.isValidSpeed(value)) {
                    state = state.copy(polarTargetSpeed = value)
                    updated = true
                }
            }
            SignalKPaths.PERF_TARGET_ANGLE -> {
                if (!value.isNaN()) {
                    state = state.copy(targetWindAngleApparent = value)
                    updated = true
                }
            }
            SignalKPaths.PERF_RACING_TIMER -> {
                if (!value.isNaN()) {
                    state = state.copy(racingTimer = value)
                    updated = true
                }
            }
        }
        return Pair(state, updated)
    }

    private fun parseSailsValue(s: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val normalizedPath = if (path.startsWith("steering.sails.")) path.removePrefix("steering.") else path
        
        when {
            normalizedPath == "sails.reefs" -> {
                val r = (valueObj as? Number)?.toInt()
                if (r != null) {
                    state = state.copy(reefs = r)
                    updated = true
                }
            }
            normalizedPath == "sails.activeSailPlan" -> {
                if (valueObj != null) {
                    state = state.copy(activeSailPlan = valueObj.toString())
                    updated = true
                }
            }
            normalizedPath == "sails.inventory" && valueObj is Map<*, *> -> {
                val sails = mutableListOf<Sail>()
                valueObj.forEach { (key, value) ->
                    if (value is Map<*, *>) {
                        val obj = value["value"] as? Map<*, *> ?: value
                        sails.add(Sail(
                            id = key.toString(),
                            name = obj["name"]?.toString() ?: key.toString(),
                            type = obj["type"]?.toString() ?: "",
                            area = (obj["area"] as? Number)?.toDouble(),
                            active = obj["active"] as? Boolean ?: false,
                            reefs = (obj["reefs"] as? Number)?.toInt(),
                            maxReefs = (value["meta"] as? Map<*, *>)?.get("max") as? Int
                        ))
                    }
                }
                state = state.copy(sailInventory = sails)
                updated = true
            }
            normalizedPath.startsWith("sails.inventory.") -> {
                val parts = normalizedPath.removePrefix("sails.inventory.").split(".")
                if (parts.isNotEmpty()) {
                    val sailId = parts[0]
                    val attr = parts.getOrNull(1)
                    val currentList = state.sailInventory.toMutableList()
                    val idx = currentList.indexOfFirst { it.id == sailId }
                    if (idx != -1) {
                        val existing = currentList[idx]
                        val modified = when (attr) {
                            "active" -> existing.copy(active = valueObj as? Boolean ?: (valueObj?.toString() == "true"))
                            "reefs" -> existing.copy(reefs = (valueObj as? Number)?.toInt())
                            "area" -> existing.copy(area = (valueObj as? Number)?.toDouble())
                            "name" -> existing.copy(name = valueObj?.toString() ?: existing.name)
                            "type" -> existing.copy(type = valueObj?.toString() ?: existing.type)
                            else -> existing
                        }
                        currentList[idx] = modified
                        state = state.copy(sailInventory = currentList)
                        updated = true
                    } else if (valueObj is Map<*, *>) {
                        val obj = valueObj["value"] as? Map<*, *> ?: valueObj
                        currentList.add(Sail(
                            id = sailId,
                            name = obj["name"]?.toString() ?: sailId,
                            type = obj["type"]?.toString() ?: "",
                            area = (obj["area"] as? Number)?.toDouble(),
                            active = obj["active"] as? Boolean ?: false,
                            reefs = (obj["reefs"] as? Number)?.toInt(),
                            maxReefs = (valueObj["meta"] as? Map<*, *>)?.get("max") as? Int
                        ))
                        state = state.copy(sailInventory = currentList)
                        updated = true
                    }
                }
            }
            normalizedPath.startsWith("sails.active.") -> {
                val sailId = normalizedPath.removePrefix("sails.active.")
                val isActive = valueObj as? Boolean ?: (valueObj?.toString() == "true")
                val currentList = state.sailInventory.map { sail ->
                    if (sail.id == sailId) sail.copy(active = isActive) else sail
                }
                state = state.copy(sailInventory = currentList)
                updated = true
            }
        }
        return Pair(state, updated)
    }

    private fun parseAutopilotValue(s: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN

        when (path) {
            SignalKPaths.STEERING_AUTOPILOT_STATE -> {
                val rawStr = valueObj as? String
                // A missing or non-string value must not fabricate "standby"; keep last known state.
                if (!rawStr.isNullOrEmpty()) {
                    // EB3-01: steering.json (Signal K 1.8.4) names the mode
                    // "route"; pypilot's dialect calls it "track". The parser
                    // previously aliased ROUTE -> "track", a non-spec value that
                    // hid what a spec-conformant server actually sent. The raw
                    // (lowercased) value now flows through and every mode
                    // consumer accepts both spellings.
                    val normalized = rawStr.lowercase(Locale.US)
                    var nextPendingMode = state.pendingAutopilotState
                    if (isSameAutopilotMode(normalized, nextPendingMode)) {
                        nextPendingMode = null
                    }
                    state = state.copy(autopilotState = normalized, pendingAutopilotState = nextPendingMode)
                    updated = true
                }
            }
            SignalKPaths.STEERING_AUTOPILOT_DUTY_CYCLE -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    updated = true
                }
            }
            SignalKPaths.STEERING_ACTUATOR_CURRENT -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    updated = true
                }
            }
            SignalKPaths.STEERING_RUDDER_ANGLE -> {
                if (!value.isNaN()) {
                    state = dataBroker.applyRudderUpdate(state, value, now)
                    updated = true
                }
            }
            SignalKPaths.STEERING_AUTOPILOT_TARGET_HDG_TRUE -> {
                if (!value.isNaN()) {
                    var nextPendingHeading = state.pendingTargetHeading
                    if (nextPendingHeading != null && abs(value - nextPendingHeading) < 0.02) {
                        nextPendingHeading = null
                    }
                    state = state.copy(autopilotHeadingSet = value, pendingTargetHeading = nextPendingHeading)
                    updated = true
                }
            }
            SignalKPaths.STEERING_AUTOPILOT_TARGET_HDG_MAG -> {
                if (!value.isNaN()) {
                    state = state.copy(autopilotHeadingSet = value)
                    updated = true
                }
            }
            SignalKPaths.STEERING_AUTOPILOT_TARGET_AWA -> {
                if (!value.isNaN()) {
                    state = state.copy(autopilotWindAngleSet = value)
                    updated = true
                }
            }
            SignalKPaths.STEERING_AUTOPILOT_SEA_STATE -> {
                val seaState = (valueObj as? Number)?.toInt()
                if (seaState != null) {
                    state = state.copy(seaState = seaState)
                    updated = true
                }
            }
            else -> {
                when {
                    path.startsWith(SignalKPaths.STEERING_AUTOPILOT_CONFIG_PREFIX) -> {
                        val field = path.removePrefix(SignalKPaths.STEERING_AUTOPILOT_CONFIG_PREFIX)
                        state = updatePypilotConfig(state, field, valueObj)
                        updated = true
                    }
                    path.startsWith(SignalKPaths.STEERING_AUTOPILOT_SERVO_PREFIX) -> {
                        val field = path.removePrefix(SignalKPaths.STEERING_AUTOPILOT_SERVO_PREFIX)
                        state = updatePypilotServo(state, field, valueObj)
                        updated = true
                    }
                    path.startsWith(SignalKPaths.STEERING_AUTOPILOT_CALIBRATION_PREFIX) -> {
                        val field = path.removePrefix(SignalKPaths.STEERING_AUTOPILOT_CALIBRATION_PREFIX)
                        state = updatePypilotCalibration(state, field, valueObj)
                        updated = true
                    }
                }
            }
        }
        return Pair(state, updated)
    }

    /**
     * Reconciliation helper (EB3-01): steering.json (Signal K 1.8.4) calls the
     * route-following mode "route" while pypilot's dialect calls it "track",
     * so a plugin command in one dialect may be echoed by the server in the
     * other. Treat the pair as the same mode when clearing the pending
     * command; every other value must match exactly.
     */
    private fun isSameAutopilotMode(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        val first = a.lowercase(Locale.US)
        val second = b.lowercase(Locale.US)
        if (first == second) return true
        return (first == "track" && second == "route") || (first == "route" && second == "track")
    }

    private fun parseSystemValue(s: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN

        when {
            path.startsWith(SignalKPaths.RIGGING_LOAD_PREFIX) -> {
                val instance = path.removePrefix(SignalKPaths.RIGGING_LOAD_PREFIX)
                if (!value.isNaN()) {
                    val loads = state.riggingLoads.toMutableMap()
                    loads[instance] = value
                    state = state.copy(riggingLoads = loads)
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.ELECTRICAL_AC_PREFIX) -> {
                val acPath = path.removePrefix(SignalKPaths.ELECTRICAL_AC_PREFIX)
                if (!value.isNaN()) {
                    val custom = state.customValues.toMutableMap()
                    custom[path] = value
                    state = state.copy(customValues = custom)
                    
                    // Detailed AC mapping if instance matches common patterns
                    if (acPath.endsWith(".voltage") || acPath.endsWith(".current") || acPath.endsWith(".frequency") || acPath.endsWith(".power")) {
                        updated = true
                    }
                }
            }
            path.startsWith(SignalKPaths.PROPULSION_PREFIX) -> {
                val parts = path.removePrefix(SignalKPaths.PROPULSION_PREFIX).split(".")
                if (parts.size >= 2) {
                    val instance = parts[0]
                    state = when (parts[1]) {
                        "revolutions" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                updateEngine(state, instance) { it.copy(revolutions = value) }
                            } else state
                        }
                        "temperature" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                updateEngine(state, instance) { it.copy(temperature = value) }
                            } else state
                        }
                        "oilPressure" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                updateEngine(state, instance) { it.copy(oilPressure = value) }
                            } else state
                        }
                        "oilTemperature" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(oilTemperature = value) }
                            } else state
                        }
                        "coolantTemperature" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                updateEngine(state, instance) { it.copy(coolantTemperature = value) }
                            } else state
                        }
                        "alternatorVoltage" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(alternatorVoltage = value) }
                            } else state
                        }
                        "alternatorCurrent", "current" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(alternatorCurrent = value) }
                            } else state
                        }
                        "fuelRate" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(fuelRate = value) }
                            } else state
                        }
                        "state" -> {
                            val str = valueObj?.toString()
                            updateEngine(state, instance) { it.copy(state = str) }
                        }
                        "boostPressure" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(boostPressure = value) }
                            } else state
                        }
                        "engineLoad", "load" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                updateEngine(state, instance) { it.copy(load = value) }
                            } else state
                        }
                        "exhaustTemperature" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(exhaustTemperature = value) }
                            } else state
                        }
                        "runTime" -> {
                            if (!value.isNaN()) {
                                val stateWithRunTime = updateEngine(state, instance) { it.copy(runTime = value) }
                                if (instance == "0") {
                                    stateWithRunTime.copy(engineHours = value / 3600.0)
                                } else {
                                    stateWithRunTime
                                }
                            } else state
                        }
                        "transmissionGear", "gear" -> {
                            val gear = valueObj?.toString()
                            updateEngine(state, instance) { it.copy(transmissionGear = gear) }
                        }
                        "transmissionPressure" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(transmissionPressure = value) }
                            } else state
                        }
                        "transmissionOilTemperature" -> {
                            if (!value.isNaN()) {
                                updateEngine(state, instance) { it.copy(transmissionOilTemperature = value) }
                            } else state
                        }
                        "transmission" -> {
                            // Signal K spec (schemas/groups/propulsion.json): the spec nests
                            // gear and transmission oil data under propulsion.<id>.transmission.*;
                            // the flattened keys above remain for senders that use them.
                            when (parts.getOrNull(2)) {
                                "gear" -> {
                                    val gear = valueObj?.toString()
                                    updateEngine(state, instance) { it.copy(transmissionGear = gear) }
                                }
                                "oilPressure" -> {
                                    if (!value.isNaN()) {
                                        updateEngine(state, instance) { it.copy(transmissionPressure = value) }
                                    } else state
                                }
                                "oilTemperature" -> {
                                    if (!value.isNaN()) {
                                        updateEngine(state, instance) { it.copy(transmissionOilTemperature = value) }
                                    } else state
                                }
                                else -> state
                            }
                        }
                        "fuel" -> {
                            // Signal K spec (schemas/groups/propulsion.json): fuel.rate is m3/s
                            // and feeds the same field the flattened 'fuelRate' key uses
                            // (calculateEfficiencyMetrics consumes m3/s).
                            if (parts.getOrNull(2) == "rate" && !value.isNaN()) {
                                updateEngine(state, instance) { it.copy(fuelRate = value) }
                            } else state
                        }
                        else -> state
                    }
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.BATTERIES_PREFIX) -> {
                val parts = path.removePrefix(SignalKPaths.BATTERIES_PREFIX).split(".")
                if (parts.size >= 2) {
                    val instance = parts[0]
                    state = when (parts[1]) {
                        "voltage" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                if (instance == "0" || state.batteries.isEmpty()) {
                                    state = state.copy(batteryVoltage = value)
                                }
                                updateBattery(state, instance) { it.copy(voltage = value) }
                            } else state
                        }
                        "current" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                if (instance == "0" || state.batteries.isEmpty()) {
                                    state = state.copy(batteryCurrent = value)
                                }
                                updateBattery(state, instance) { it.copy(current = value) }
                            } else state
                        }
                        "temperature" -> {
                            if (!value.isNaN()) {
                                updateBattery(state, instance) { it.copy(temperature = value) }
                            } else state
                        }
                        "capacity" -> {
                            if (parts.size >= 3 && parts[2] == "stateOfCharge" && !value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                if (instance == "0" || state.batteries.isEmpty()) {
                                    state = state.copy(batterySoc = value)
                                }
                                updateBattery(state, instance) { it.copy(stateOfCharge = value) }
                            } else if (parts.size >= 3 && parts[2] == "timeRemaining" && !value.isNaN()) {
                                updateBattery(state, instance) { it.copy(timeRemaining = value) }
                            } else state
                        }
                        "cells" -> {
                            if (valueObj is JSONObject) {
                                val cellList = mutableListOf<Double>()
                                val keys = valueObj.keys()
                                while (keys.hasNext()) {
                                    val cell = keys.next()
                                    val v = valueObj.optDouble(cell, Double.NaN)
                                    if (!v.isNaN()) {
                                        cellList.add(v)
                                    }
                                }
                                updateBattery(state, instance) { it.copy(cellVoltages = cellList) }
                            } else state
                        }
                        else -> state
                    }
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.TANKS_PREFIX) -> {
                val parts = path.removePrefix(SignalKPaths.TANKS_PREFIX).split(".")
                if (parts.size >= 3) {
                    val type = parts[0]
                    val instance = parts[1]
                    val field = parts[2]
                    state = when (field) {
                        "currentLevel" -> {
                            if (!value.isNaN()) {
                                historyManager.getBuffer(path).add(Pair(value, now))
                                updateTank(state, instance, type) { it.copy(currentLevel = value) }
                            } else state
                        }
                        "capacity" -> {
                            if (!value.isNaN()) {
                                updateTank(state, instance, type) { it.copy(capacity = value) }
                            } else state
                        }
                        "currentVolume" -> {
                            // Signal K spec (schemas/groups/tanks.json): currentVolume is m3.
                            // Previously unhandled, so spec servers publishing it were ignored.
                            if (!value.isNaN()) {
                                updateTank(state, instance, type) { it.copy(currentVolume = value) }
                            } else state
                        }
                        else -> state
                    }
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.CHARGERS_PREFIX) -> {
                val parts = path.removePrefix(SignalKPaths.CHARGERS_PREFIX).split(".")
                if (parts.size >= 2) {
                    val instance = parts[0]
                    state = when (parts[1]) {
                        "mode" -> updateCharger(state, instance) { it.copy(mode = valueObj?.toString()) }
                        "state" -> updateCharger(state, instance) { it.copy(state = valueObj?.toString()) }
                        else -> state
                    }
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.INVERTERS_PREFIX) -> {
                val parts = path.removePrefix(SignalKPaths.INVERTERS_PREFIX).split(".")
                if (parts.size >= 2) {
                    val instance = parts[0]
                    state = when (parts[1]) {
                        "state" -> updateInverter(state, instance) { it.copy(state = valueObj?.toString()) }
                        "mode" -> updateInverter(state, instance) { it.copy(mode = valueObj?.toString()) }
                        "acVoltage" -> if (!value.isNaN()) updateInverter(state, instance) { it.copy(acVoltage = value) } else state
                        "acCurrent" -> if (!value.isNaN()) updateInverter(state, instance) { it.copy(acCurrent = value) } else state
                        "acFrequency" -> if (!value.isNaN()) updateInverter(state, instance) { it.copy(acFrequency = value) } else state
                        "load" -> if (!value.isNaN()) updateInverter(state, instance) { it.copy(load = value) } else state
                        else -> state
                    }
                    updated = true
                }
            }
            path.startsWith("electrical.watermakers.") || path.startsWith("watermakers.") -> {
                val prefix = if (path.startsWith("electrical.watermakers.")) "electrical.watermakers." else "watermakers."
                val parts = path.removePrefix(prefix).split(".")
                if (parts.size >= 2) {
                    val watermakerId = parts[0]
                    val watermakerField = parts[1]
                    state = when (watermakerField) {
                        "state" -> updateWatermaker(state, watermakerId) { it.copy(state = valueObj?.toString()) }
                        "rate", "productionRate" -> if (!value.isNaN()) updateWatermaker(state, watermakerId) { it.copy(rate = value) } else state
                        "salinity" -> if (!value.isNaN()) updateWatermaker(state, watermakerId) { it.copy(salinity = value) } else state
                        "totalProduction" -> if (!value.isNaN()) updateWatermaker(state, watermakerId) { it.copy(totalProduction = value) } else state
                        else -> state
                    }
                    updated = true
                }
            }
            path.startsWith("electrical.solar.") -> {
                val field = path.removePrefix("electrical.solar.")
                if (field.endsWith(".current") && !value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(solarCurrent = value)
                    updated = true
                }
            }
            path.startsWith("electrical.switches.") || (path.startsWith("electrical.") && (path.endsWith(".state") || path.endsWith(".dimmingLevel"))) || path.endsWith(".dimmingLevel") -> {
                val switchPath = when {
                    path.startsWith("electrical.switches.") -> path.removePrefix("electrical.switches.").substringBefore(".")
                    path.startsWith("electrical.") -> path.removePrefix("electrical.").removeSuffix(".state").removeSuffix(".dimmingLevel")
                    else -> path
                }
                if (path.endsWith(".dimmingLevel")) {
                    val level = (valueObj as? Number)?.toDouble() ?: Double.NaN
                    if (!level.isNaN()) {
                        val dimmers = state.dimmers.toMutableMap()
                        dimmers[switchPath] = level
                        state = state.copy(dimmers = dimmers)
                        updated = true
                    }
                } else {
                    val switchState = when (valueObj) {
                        is Boolean -> valueObj
                        is Number -> valueObj.toDouble() > 0.5
                        is String -> valueObj.lowercase(Locale.US) == "on" || valueObj.lowercase(Locale.US) == "true" || valueObj == "1"
                        else -> false
                    }
                    val switches = state.switches.toMutableMap()
                    switches[switchPath] = switchState
                    state = state.copy(switches = switches)
                    updated = true
                }
            }
        }
        return Pair(state, updated)
    }

    private fun parseEnvironmentValue(s: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN

        when (path) {
            SignalKPaths.ENV_WATER_SALINITY -> {
                if (!value.isNaN()) {
                    state = state.copy(waterSalinity = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_AIR_DEW_POINT -> {
                if (!value.isNaN()) {
                    state = state.copy(airDewPoint = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_WATER_TEMP -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(waterTemperature = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_OUTSIDE_TEMP -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(outsideTemperature = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_OUTSIDE_PRESSURE -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(outsidePressure = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_OUTSIDE_HUMIDITY -> {
                if (!value.isNaN()) {
                    state = state.copy(outsideHumidity = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_WIND_ANGLE_TRUE -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    val corrected = (value + 2 * Math.PI) % (2 * Math.PI)
                    state = state.copy(trueWindAngle = corrected)
                    updated = true
                }
            }
            SignalKPaths.ENV_WIND_DIRECTION_TRUE -> {
                if (!value.isNaN()) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    historyManager.getBuffer(SignalKPaths.NAV_TWD).add(Pair(value, now))
                    val corrected = (value + 2 * Math.PI) % (2 * Math.PI)
                    state = state.copy(windDirectionTrue = corrected, timeOfWindFix = now)
                    updated = true
                }
            }
            SignalKPaths.ENV_WIND_SPEED_TRUE -> {
                if (MarineStateConstants.isValidWindSpeed(value)) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(windSpeedTrue = value, timeOfWindFix = now)
                    updated = true
                }
            }
            SignalKPaths.ENV_DEPTH_BELOW_KEEL -> {
                if (MarineStateConstants.isValidDepth(value)) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(depthBelowKeel = value, timeOfDepthFix = now)
                    updated = true
                }
            }
            SignalKPaths.ENV_DEPTH_SURFACE_TO_TRANSDUCER -> {
                if (MarineStateConstants.isValidDepth(value)) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(depthSurfaceToTransducer = value, timeOfDepthFix = now)
                    updated = true
                }
            }
            SignalKPaths.ENV_DEPTH_BELOW_TRANSDUCER -> {
                if (MarineStateConstants.isValidDepth(value)) {
                    historyManager.getBuffer(path).add(Pair(value, now))
                    state = state.copy(depthBelowTransducer = value, timeOfDepthFix = now)
                    updated = true
                }
            }
            SignalKPaths.NAV_SET_TRUE -> {
                if (!value.isNaN()) {
                    state = state.copy(setTrue = value, timeOfDriftFix = now)
                    updated = true
                }
            }
            SignalKPaths.NAV_DRIFT -> {
                if (!value.isNaN()) {
                    state = state.copy(drift = value, timeOfDriftFix = now)
                    updated = true
                }
            }
            SignalKPaths.ENV_TIDE_HEIGHT -> {
                if (!value.isNaN()) {
                    val currentTide = state.tide ?: TideState()
                    val nextTide = currentTide.copy(height = value, heightNow = value)
                    state = state.copy(tide = nextTide)
                    updated = true
                }
            }
            SignalKPaths.ENV_MOON_PHASE -> {
                if (!value.isNaN()) {
                    state = state.copy(moonPhase = value)
                    updated = true
                }
            }
            SignalKPaths.ENV_SUNLIGHT_MODE -> {
                val mode = valueObj?.toString()
                if (!mode.isNullOrEmpty()) {
                    state = state.copy(sunlightMode = mode)
                    updated = true
                }
            }
            else -> {
                if (path.startsWith(SignalKPaths.ENV_TIDE_PREFIX) || path.startsWith(SignalKPaths.ENV_CURRENT_PREFIX)) {
                    if (!value.isNaN()) {
                        val custom = state.customValues.toMutableMap()
                        custom[path] = value
                        state = state.copy(customValues = custom)
                        updated = true
                    }
                }
            }
        }
        return Pair(state, updated)
    }

    private fun parseOtherValue(s: MarineState, path: String, valueObj: Any?, source: String?): Pair<MarineState, Boolean> {
        var state = s
        var updated = false
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN

        when {
            path == SignalKPaths.NAME -> {
                val name = valueObj?.toString()
                if (!name.isNullOrEmpty()) {
                    state = state.copy(vesselName = name)
                    updated = true
                }
            }
            path == "mmsi" -> {
                val mmsi = (valueObj as? Number)?.toInt() ?: valueObj?.toString()?.toIntOrNull()
                if (mmsi != null && MarineStateConstants.isValidMmsi(mmsi)) {
                    state = state.copy(vesselMmsi = mmsi)
                    updated = true
                }
            }
            path == SignalKPaths.FLAG -> {
                val flag = valueObj?.toString()
                if (!flag.isNullOrEmpty()) {
                    state = state.copy(vesselFlag = flag)
                    updated = true
                }
            }
            path == SignalKPaths.PORT -> {
                val port = valueObj?.toString()
                if (!port.isNullOrEmpty()) {
                    state = state.copy(vesselPort = port)
                    updated = true
                }
            }
            path == SignalKPaths.UUID -> {
                val uuid = valueObj?.toString()
                if (!uuid.isNullOrEmpty()) {
                    state = state.copy(vesselUuid = uuid)
                    updated = true
                }
            }
            path == SignalKPaths.NAV_AIS_BUDDIES -> {
                if (valueObj is JSONArray) {
                    val buddies = mutableSetOf<Int>()
                    for (i in 0 until valueObj.length()) {
                        val mmsi = valueObj.optInt(i, -1)
                        if (mmsi != -1) buddies.add(mmsi)
                    }
                    state = state.copy(aisBuddies = buddies)
                    updated = true
                }
            }
            path == SignalKPaths.DESIGN_TYPE -> {
                // Signal K design.type is usually a string (e.g., 'sail'), while MarineState.vesselType is an Int.
                // We keep this here to avoid unused property warnings and for future mapping.
            }
            path == SignalKPaths.DESIGN_LENGTH_OVERALL -> {
                if (!value.isNaN()) {
                    state = state.copy(vesselLength = value)
                    updated = true
                }
            }
            path == SignalKPaths.DESIGN_BEAM -> {
                if (!value.isNaN()) {
                    state = state.copy(vesselBeam = value)
                    updated = true
                }
            }
            path == SignalKPaths.DESIGN_AIR_DRAFT -> {
                if (!value.isNaN()) {
                    state = state.copy(airDraft = value)
                    updated = true
                }
            }
            path == SignalKPaths.DESIGN_DISPLACEMENT -> {
                if (!value.isNaN()) {
                    state = state.copy(displacement = value)
                    updated = true
                }
            }
            path == SignalKPaths.COMMUNICATION_CREW_NAMES -> {
                if (valueObj is JSONArray) {
                    val names = (0 until valueObj.length()).mapNotNull { valueObj.optString(it) }
                    state = state.copy(crewNames = names)
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.MEDIA_FUSION_PREFIX) || path == SignalKPaths.MEDIA_TITLE -> {
                var media = state.mediaInfo ?: MediaInfo()
                when (path) {
                    SignalKPaths.MEDIA_TITLE -> media = media.copy(title = valueObj?.toString())
                    SignalKPaths.MEDIA_ARTIST -> media = media.copy(artist = valueObj?.toString())
                    SignalKPaths.MEDIA_PLAYBACK_STATE -> media = media.copy(playbackState = valueObj?.toString())
                    SignalKPaths.MEDIA_SOURCE -> media = media.copy(source = valueObj?.toString())
                    SignalKPaths.MEDIA_VOLUME -> media = media.copy(volume = (valueObj as? Number)?.toDouble())
                }
                state = state.copy(mediaInfo = media)
                updated = true
            }
            path == SignalKPaths.NOTIFICATIONS_WATCHDOG -> {
                if (valueObj is JSONObject) {
                    val message = valueObj.optString("message", "")
                    val stateStr = valueObj.optString("state", "normal").lowercase(Locale.US)
                    val notificationState = when (stateStr) {
                        "alert" -> NotificationState.ALERT
                        "warn" -> NotificationState.WARN
                        "alarm" -> NotificationState.ALARM
                        "emergency" -> NotificationState.EMERGENCY
                        else -> NotificationState.NORMAL
                    }
                    state = state.copy(watchdogStatus = SignalKNotification(message, notificationState, source = source))
                    updated = true
                } else if (valueObj == null) {
                    state = state.copy(watchdogStatus = null)
                    updated = true
                }
            }
            path.startsWith(SignalKPaths.NOTIFICATIONS_PREFIX) -> {
                if (valueObj is JSONObject) {
                    val message = valueObj.optString("message", "")
                    val stateStr = valueObj.optString("state", "normal")
                    val methodArray = valueObj.optJSONArray("method")
                    val methods = if (methodArray != null) {
                        (0 until methodArray.length()).map { methodArray.getString(it) }
                    } else emptyList()

                    val notificationState = when (stateStr.lowercase(Locale.US)) {
                        "alert" -> NotificationState.ALERT
                        "warn" -> NotificationState.WARN
                        "alarm" -> NotificationState.ALARM
                        "emergency" -> NotificationState.EMERGENCY
                        else -> NotificationState.NORMAL
                    }

                    val updatedNotifications = state.notifications.toMutableMap()
                    if (notificationState == NotificationState.NORMAL) {
                        updatedNotifications.remove(path)
                    } else {
                        updatedNotifications[path] = SignalKNotification(
                            message = message,
                            state = notificationState,
                            methods = methods,
                            source = source
                        )
                    }

                    if (path == SignalKPaths.NOTIFICATIONS_MOB) {
                        var mobLat: Double? = null
                        var mobLon: Double? = null
                        // Robust regex for coordinates in various formats (e.g., "52.3456, 4.5678" or "LAT: 52.34 LON: 4.56")
                        val latLonRegex = Regex("([-+]?\\d*\\.?\\d+)[,\\s\\w:]+([-+]?\\d*\\.?\\d+)")
                        val match = latLonRegex.find(message)
                        if (match != null) {
                            val lat = match.groupValues[1].toDoubleOrNull()
                            val lon = match.groupValues[2].toDoubleOrNull()
                            // Regex extraction is best-effort; garbage must not become a fake MOB position.
                            if (lat != null && lon != null &&
                                MarineStateConstants.isValidLat(lat) && MarineStateConstants.isValidLon(lon)
                            ) {
                                mobLat = lat
                                mobLon = lon
                            }
                        }
                        state = state.copy(
                            isMobActive = notificationState != NotificationState.NORMAL,
                            mobLatitude = mobLat,
                            mobLongitude = mobLon
                        )
                    }

                    state = state.copy(notifications = updatedNotifications)
                    updated = true
                } else if (valueObj is String) {
                    val stateStr = "alert"
                    val notificationState = NotificationState.ALERT
                    val updatedNotifications = state.notifications.toMutableMap()
                    updatedNotifications[path] = SignalKNotification(
                        message = valueObj,
                        state = notificationState,
                        methods = listOf("visual"),
                        source = source
                    )
                    state = state.copy(notifications = updatedNotifications)
                    updated = true
                }
            }
            path == SignalKPaths.COMMUNICATION_VHF_CHANNEL -> {
                val chan = valueObj?.toString()
                if (!chan.isNullOrEmpty()) {
                    state = state.copy(vhfChannel = chan)
                    updated = true
                }
            }
            path == SignalKPaths.VHFINFO_NEARBY -> {
                // E79 (htool/vhfinfo): the compact ordered snapshot of
                // nearby VHF areas; replaced wholesale on every cycle
                // (the plugin resends the full list, possibly empty).
                state = state.copy(vhfinfoNearby = parseVhfinfoHits(valueObj))
                updated = true
            }
            path.startsWith(SignalKPaths.SAILS_INVENTORY) -> {
                val names = path.removePrefix(SignalKPaths.SAILS_INVENTORY).split(".")
                if (names.size >= 2) {
                    val sailId = names[0]
                    val field = names[1]
                    val currentSails = state.sailInventory.toMutableList()
                    val idx = currentSails.indexOfFirst { it.id == sailId }
                    val sail = if (idx >= 0) currentSails[idx] else Sail(id = sailId, name = sailId, type = "")
                    val nextSail = when (field) {
                        "name" -> sail.copy(name = valueObj?.toString() ?: sail.name)
                        "type" -> sail.copy(type = valueObj?.toString() ?: sail.type)
                        "area" -> sail.copy(area = (valueObj as? Number)?.toDouble() ?: sail.area)
                        "active" -> sail.copy(active = valueObj == true || valueObj?.toString() == "true")
                        "reefs" -> sail.copy(reefs = (valueObj as? Number)?.toInt() ?: sail.reefs)
                        else -> sail
                    }
                    if (idx >= 0) currentSails[idx] = nextSail else currentSails.add(nextSail)
                    state = state.copy(sailInventory = currentSails)
                    updated = true
                }
            }
        }
        return Pair(state, updated)
    }

    /**
     * E79: parses the compact vhfinfo.nearby array delta (verified
     * verbatim from the VHFinfo plugin's deltas.js): [{id, distance
     * (meters, nullable), bearing (radians, nullable)}...]. Anything that
     * is not a JSON array of objects with a non-empty id yields an empty
     * list - the plugin resends the full snapshot every cycle, so an
     * empty array legitimately clears the list.
     */
    private fun parseVhfinfoHits(valueObj: Any?): List<VhfinfoHit> {
        val array = valueObj as? JSONArray ?: return emptyList()
        val hits = mutableListOf<VhfinfoHit>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            if (id.isEmpty()) continue
            hits.add(VhfinfoHit(
                id = id,
                distanceM = if (obj.isNull("distance")) null else obj.optDouble("distance"),
                bearingRad = if (obj.isNull("bearing")) null else obj.optDouble("bearing")
            ))
        }
        return hits
    }

    private fun parseTelemetryValue(marineState: MarineState, path: String, valueObj: Any?, now: Long): Pair<MarineState, Boolean> {
        val value = (valueObj as? Number)?.toDouble() ?: Double.NaN
        if (value.isNaN()) return Pair(marineState, false)

        var state = marineState
        var updated = false

        when (path) {
            SignalKPaths.NAV_LOG -> {
                state = state.copy(log = value)
                updated = true
            }
            SignalKPaths.NAV_TRIP_LOG -> {
                state = state.copy(tripLog = value)
                updated = true
            }
            SignalKPaths.PERF_POLAR_RATIO -> {
                state = state.copy(polarSpeedRatio = value)
                updated = true
            }
            SignalKPaths.PERF_VMG -> {
                state = state.copy(velocityMadeGood = value)
                updated = true
            }
        }
        return Pair(state, updated)
    }

    fun processVesselTree(tree: Map<String, Any>, initialState: MarineState): Pair<MarineState, Boolean> {
        var updated = false
        var current = initialState

        fun extractValue(path: String): Any? {
            val parts = path.split(".")
            var node: Any? = tree
            for (part in parts) {
                node = (node as? Map<*, *>)?.get(part)
                if (node == null) break
            }
            return (node as? Map<*, *>)?.get("value")
        }

        extractValue(SignalKPaths.NAV_POSITION)?.let { pos ->
            if (pos is Map<*, *>) {
                val lat = (pos["latitude"] as? Number)?.toDouble() ?: Double.NaN
                val lon = (pos["longitude"] as? Number)?.toDouble() ?: Double.NaN
                if (MarineStateConstants.isValidLat(lat) && MarineStateConstants.isValidLon(lon)) {
                    current = current.copy(latitude = lat, longitude = lon)
                    updated = true
                }
            }
        }

        extractValue(SignalKPaths.NAV_SPEED_OVER_GROUND)?.let { sog ->
            if (sog is Number && MarineStateConstants.isValidSpeed(sog.toDouble())) {
                current = current.copy(speedOverGround = sog.toDouble())
                updated = true
            }
        }

        extractValue(SignalKPaths.NAV_COURSE_OVER_GROUND)?.let { cog ->
            if (cog is Number) {
                current = current.copy(courseOverGroundTrue = cog.toDouble())
                updated = true
            }
        }

        extractValue(SignalKPaths.NAV_HEADING_TRUE)?.let { hdg ->
            if (hdg is Number) {
                current = current.copy(headingTrue = hdg.toDouble())
                updated = true
            }
        }

        extractValue(SignalKPaths.ENV_DEPTH_BELOW_KEEL)?.let { depth ->
            if (depth is Number && MarineStateConstants.isValidDepth(depth.toDouble())) {
                current = current.copy(depthBelowKeel = depth.toDouble())
                updated = true
            }
        }

        extractValue(SignalKPaths.SAILS_REEFS)?.let { reefs ->
            if (reefs is Number) {
                current = current.copy(reefs = reefs.toInt())
                updated = true
            }
        }

        extractValue(SignalKPaths.SAILS_ACTIVE_PLAN)?.let { plan ->
            current = current.copy(activeSailPlan = plan.toString())
            updated = true
        }

        extractValue(SignalKPaths.SAILS_INVENTORY)?.let { inv ->
            if (inv is Map<*, *>) {
                val sails = mutableListOf<Sail>()
                inv.forEach { (key, value) ->
                    if (value is Map<*, *>) {
                        val obj = value["value"] as? Map<*, *> ?: value
                        sails.add(Sail(
                            id = key.toString(),
                            name = obj["name"]?.toString() ?: key.toString(),
                            type = obj["type"]?.toString() ?: "",
                            area = (obj["area"] as? Number)?.toDouble(),
                            active = obj["active"] as? Boolean ?: false,
                            reefs = (obj["reefs"] as? Number)?.toInt(),
                            maxReefs = (value["meta"] as? Map<*, *>)?.get("max") as? Int
                        ))
                    }
                }
                current = current.copy(sailInventory = sails)
                updated = true
            }
        }

        return Pair(current, updated)
    }

    private fun updateEngine(state: MarineState, instance: String, transform: (Engine) -> Engine): MarineState {
        val engines = state.engines.toMutableMap()
        val engine = engines[instance] ?: Engine(instance = instance)
        engines[instance] = transform(engine)
        return state.copy(engines = engines)
    }

    private fun updateBattery(state: MarineState, instance: String, transform: (Battery) -> Battery): MarineState {
        val batteries = state.batteries.toMutableMap()
        val battery = batteries[instance] ?: Battery(instance = instance)
        val meta = state.pathMeta["electrical.batteries.$instance"]
        val displayName = meta?.get("displayName") as? String
        batteries[instance] = transform(battery.copy(name = displayName ?: battery.name))
        return state.copy(batteries = batteries)
    }

    private fun updateCharger(state: MarineState, instance: String, transform: (Charger) -> Charger): MarineState {
        val chargers = state.chargers.toMutableMap()
        val charger = chargers[instance] ?: Charger(instance = instance)
        val meta = state.pathMeta["electrical.chargers.$instance"]
        val displayName = meta?.get("displayName") as? String
        chargers[instance] = transform(charger.copy(name = displayName ?: charger.name))
        return state.copy(chargers = chargers)
    }

    private fun updateInverter(state: MarineState, instance: String, transform: (Inverter) -> Inverter): MarineState {
        val inverters = state.inverters.toMutableMap()
        val inverter = inverters[instance] ?: Inverter(instance = instance)
        val meta = state.pathMeta["electrical.inverters.$instance"]
        val displayName = meta?.get("displayName") as? String
        inverters[instance] = transform(inverter.copy(name = displayName ?: inverter.name))
        return state.copy(inverters = inverters)
    }

    private fun updateTank(state: MarineState, instance: String, type: String, transform: (Tank) -> Tank): MarineState {
        val tanks = state.tanks.toMutableMap()
        val key = "$type.$instance"
        val tank = tanks[key] ?: Tank(instance = instance, type = type)
        val meta = state.pathMeta["tanks.$type.$instance"]
        val displayName = meta?.get("displayName") as? String
        tanks[key] = transform(tank.copy(name = displayName ?: tank.name))
        return state.copy(tanks = tanks)
    }

    private fun updatePypilotConfig(state: MarineState, field: String, value: Any?): MarineState {
        val config = state.pypilotConfig ?: PypilotConfig()
        val v = (value as? Number)?.toDouble()
        val next = when (field) {
            "p" -> config.copy(p = v)
            "i" -> config.copy(i = v)
            "d" -> config.copy(d = v)
            "dd" -> config.copy(dd = v)
            "pr" -> config.copy(pr = v)
            "ff" -> config.copy(ff = v)
            "wg" -> config.copy(wg = v)
            "deadzone" -> config.copy(deadzone = v)
            "profile" -> config.copy(activeProfile = value?.toString())
            else -> config
        }
        return state.copy(pypilotConfig = next)
    }

    private fun updatePypilotServo(state: MarineState, field: String, value: Any?): MarineState {
        val servo = state.pypilotServo ?: PypilotServoState()
        val v = (value as? Number)?.toDouble()
        val next = when (field) {
            "voltage" -> servo.copy(voltage = v)
            "current" -> servo.copy(current = v)
            "controllerTemp" -> servo.copy(controllerTemp = v)
            "motorTemp" -> servo.copy(motorTemp = v)
            "ampHours" -> servo.copy(ampHours = v)
            "runtime" -> servo.copy(runtime = v)
            "engagement" -> servo.copy(engagement = value?.toString())
            else -> servo
        }
        return state.copy(pypilotServo = next)
    }

    private fun updatePypilotCalibration(state: MarineState, field: String, value: Any?): MarineState {
        val cal = state.pypilotCalibration ?: PypilotCalibrationState()
        val v = (value as? Number)?.toDouble()
        val next = when (field) {
            "compassProgress" -> cal.copy(compassCalibrationProgress = v)
            "accelProgress" -> cal.copy(accelCalibrationProgress = v)
            "rudderProgress" -> cal.copy(rudderCalibrationProgress = v)
            "isCalibrating" -> {
                val s = value?.toString()?.lowercase(Locale.US)
                cal.copy(isCalibrating = s == "true" || s == "on" || s == "1" || value == true)
            }
            else -> cal
        }
        return state.copy(pypilotCalibration = next)
    }

    private fun updateWatermaker(state: MarineState, instance: String, transform: (Watermaker) -> Watermaker): MarineState {
        val watermakers = state.watermakers.toMutableMap()
        val watermaker = watermakers[instance] ?: Watermaker(instance = instance)
        watermakers[instance] = transform(watermaker)
        return state.copy(watermakers = watermakers)
    }
}
