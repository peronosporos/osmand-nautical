package net.osmand.plus.plugins.nautical.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import net.osmand.PlatformUtil
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.VhfinfoHit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray

/**
 * E79 (htool/vhfinfo interop): enriches the compact vhfinfo.nearby live
 * delta (ids + distance + bearing, parsed into MarineState.vhfinfoNearby
 * by the delta parser) with the area details from the VHFinfo Signal K
 * plugin's REST endpoint (verified verbatim from its plugin/index.js):
 * GET {server}/signalk/v1/api/vhfinfo/nearby on Signal K 2.x (the
 * /plugins mount is admin-only there) with GET
 * {server}/plugins/vhfinfo/nearby as the SK 1.x fallback; both return the
 * ORDERED feature-properties array (id, name, callname, type, channel,
 * vhfdata.generic.mode, distance in meters, relativeBearing in degrees).
 *
 * The details are fetched ONLY when the delta's id set changes - the
 * order can change every cycle as distances change, and fetching on
 * every reorder would be chatty - and the merged output always carries
 * the delta's live order and distances. Without the VHFinfo server
 * plugin nothing arrives on the delta path, nothing is fetched and the
 * exposed list stays empty (the cockpit section then renders nothing).
 */
data class NearbyVhfArea(
    val id: String,
    val name: String? = null,
    val callname: String? = null,
    val type: String? = null,
    val channel: String? = null,
    val mode: String? = null,
    val distanceM: Double? = null,
    val bearingRad: Double? = null
)

class NauticalVhfInfoManager(private val app: OsmandApplication) {
    private val log = PlatformUtil.getLog(NauticalVhfInfoManager::class.java)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val client: OkHttpClient by lazy {
        NauticalPlugin.getInstance()?.okHttpClient ?: OkHttpClient()
    }

    private val _areas = MutableStateFlow<List<NearbyVhfArea>>(emptyList())
    val areas = _areas.asStateFlow()

    // id -> cached details. The VHFinfo data is static GeoJSON, so an
    // entry stays valid across cycles; the cache is bounded by the
    // number of areas ever seen near the boat.
    private val detailsById = mutableMapOf<String, NearbyVhfArea>()
    private var lastIdSet: Set<String> = emptySet()

    // The REST route that last answered (the SK 1.x/2.x mounts differ);
    // remembered so later refreshes skip the failing candidate.
    private var restPath: String? = null
    private var collectJob: Job? = null

    fun start() {
        stop()
        collectJob = scope.launch {
            NauticalPlugin.engine?.marineStateFlow?.collect { state ->
                val hits = state.vhfinfoNearby
                val idSet = hits.map { it.id }.toSet()
                if (idSet != lastIdSet) {
                    lastIdSet = idSet
                    if (idSet.isEmpty()) {
                        _areas.value = emptyList()
                    } else {
                        fetchDetails()
                        publish(hits)
                    }
                } else if (idSet.isNotEmpty()) {
                    // Live reorder/distance refresh, no REST round trip.
                    publish(hits)
                }
            }
        }
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
    }

    fun onDestroy() {
        stop()
        scope.cancel()
    }

    private fun publish(hits: List<VhfinfoHit>) {
        // Unknown-id entries are skipped: a row without a name/channel
        // is noise, not information.
        _areas.value = hits.mapNotNull { hit ->
            detailsById[hit.id]?.copy(
                distanceM = hit.distanceM,
                bearingRad = hit.bearingRad
            )
        }
    }

    private suspend fun fetchDetails() = withContext(Dispatchers.IO) {
        val base = serverBaseUrl() ?: return@withContext
        val candidates = restPath?.let { listOf(it) } ?: listOf(
            "/signalk/v1/api/vhfinfo/nearby",
            "/plugins/vhfinfo/nearby"
        )
        for (path in candidates) {
            try {
                val request = Request.Builder().url("$base$path").build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string() ?: return@use
                        restPath = path
                        parseDetails(JSONArray(body))
                        return@withContext
                    }
                }
            } catch (e: Exception) {
                log.error("vhfinfo nearby fetch failed ($path): ${e.message}")
            }
        }
    }

    private fun serverBaseUrl(): String? {
        val ip = app.settings.NAUTICAL_SERVER_IP.get().trim()
        if (ip.isEmpty()) return null
        val port = app.settings.NAUTICAL_SERVER_PORT.get()
        val protocol = if (app.settings.NAUTICAL_USE_SECURE_CONNECTION.get()) "https" else "http"
        return "$protocol://$ip:$port"
    }

    private fun parseDetails(array: JSONArray) {
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            if (id.isEmpty()) continue
            val generic = obj.optJSONObject("vhfdata")?.optJSONObject("generic")
            detailsById[id] = NearbyVhfArea(
                id = id,
                name = obj.optString("name").takeIf { it.isNotEmpty() },
                callname = obj.optString("callname").takeIf { it.isNotEmpty() },
                type = obj.optString("type").takeIf { it.isNotEmpty() },
                channel = obj.opt("channel")?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                mode = generic?.optString("mode")?.takeIf { it.isNotEmpty() },
                distanceM = null,
                bearingRad = null
            )
        }
    }
}
