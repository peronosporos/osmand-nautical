package net.osmand.plus.plugins.nautical.network

import androidx.core.net.toUri
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.osmand.PlatformUtil
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import okhttp3.OkHttpClient
import okhttp3.Request
import net.osmand.plus.plugins.nautical.utils.TemporalUtils
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicBoolean

data class VhfTransmission(
    val id: String,
    val timestamp: Long,
    val vesselName: String?,
    val channel: String?,
    val audioUrl: String,
    val durationSec: Int = 0,
    val transcription: String? = null
)

enum class VhfStatus {
    IDLE, LIVE, REPLAYING
}

/**
 * Talks to the optional VHF recording backend (EB4-02 vendor contract,
 * documented in-repo because no public spec exists; a backend version bump
 * that changes this shape breaks the poll silently):
 *
 *  - Poll: GET {NAUTICAL_VHF_BACKEND_URL}/api/recordings -> a JSON array of
 *    objects with keys id (string), timestamp (epoch millis), vessel_name
 *    (nullable), channel (nullable), filename, duration (seconds, int or
 *    double), transcription (nullable string).
 *  - Audio: replay URLs are filename-based, {url}/recordings/{filename}.
 *  - Live stream: the stream host is derived from the same backend URL
 *    (http://{uri.host}:{NAUTICAL_VHF_STREAMING_PORT}).
 *
 *  E78 (zph/signalk-vhf-watch interop): when the backend type custom-prop
 *  selects "vhfwatch", the SAME URL setting carries the Signal K server
 *  base URL and the manager adapts the plugin's REST API instead (shapes
 *  verified verbatim from its source):
 *  - Poll: GET {url}/plugins/signalk-vhf-watch/api/replay -> an object
 *    with a "segments" array; each segment carries a numeric id, channel,
 *    ISO "startedAt"/"endedAt", durationSeconds and an optional
 *    transcription object ({status, text}). vhf-watch has no vessel
 *    identity, so vesselName maps to null.
 *  - Audio: {url}/plugins/signalk-vhf-watch/api/replay/{id}.wav.
 *  - Live stream: {url}/plugins/signalk-vhf-watch/api/live.wav (no
 *    separate streaming port).
 *  Honest limit: the segment summary carries no playable flag, so the
 *  adapter cannot distinguish a voice capture from an RF-only capture -
 *  every segment is listed and eligible for auto-replay.
 *
 *  The two adapters share one poll tail: a failed fetch publishes
 *  nothing (the history keeps its last state, exactly like the vendor
 *  path on a non-2xx poll), a successful one feeds the shared
 *  sorted/history/auto-replay/notification path unchanged.
 */
class NauticalVhfManager(private val app: OsmandApplication) {

    companion object {
        /**
         * E78: custom-prop key of the VHF recording-backend type
         * ("recording", the default, selects the EB4-02 vendor contract
         * above; "vhfwatch" selects the signalk-vhf-watch adapter).
         * Persisted through the custom-render-property channel because
         * registered preferences live in the read-only OsmandSettings;
         * the comms settings screen exposes a programmatic type picker
         * bound to it.
         */
        const val VHF_BACKEND_TYPE_PROP = "nauticalVhfBackendType"
        const val VHF_BACKEND_TYPE_VENDOR = "recording"
        const val VHF_BACKEND_TYPE_VHFWATCH = "vhfwatch"
    }

    private val log = PlatformUtil.getLog(NauticalVhfManager::class.java)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val client: OkHttpClient by lazy { NauticalPlugin.getInstance()?.okHttpClient ?: OkHttpClient() }

    private val _status = MutableStateFlow(VhfStatus.IDLE)
    val status = _status.asStateFlow()

    private val _errorFlow = MutableStateFlow<String?>(null)
    val errorFlow = _errorFlow.asStateFlow()

    private val _lastTransmission = MutableStateFlow<VhfTransmission?>(null)
    val lastTransmission = _lastTransmission.asStateFlow()

    private val _history = MutableStateFlow<List<VhfTransmission>>(emptyList())
    val history = _history.asStateFlow()

    /**
     * E81 (the E75 recorded future candidate): the id of the transmission
     * whose replay is currently in progress (null when idle or live). A
     * sheet (re)opened mid-replay initializes its row spinner from this
     * value; the sheet's status collector still clears the spinner on IDLE
     * and LIVE exactly as before. Set by playReplay (the only replay entry
     * point, so auto-started replays are covered too); cleared by stopAudio
     * (which the live-stream takeover and every stop path route through) and
     * by the playback-ended listener (which returns the status to IDLE).
     */
    private val _currentReplayId = MutableStateFlow<String?>(null)
    val currentReplayId = _currentReplayId.asStateFlow()

    private var pollJob: Job? = null
    private val isStreaming = AtomicBoolean(false)

    // EB4-03: the audio arbiter is the only component that knows when VHF
    // playback actually ends; this listener returns the exposed status and
    // the streaming flag to idle so the sheet and the map widget stop
    // showing "replaying"/"live" after playback finishes instead of until
    // the next toggle. Registered lazily by the first play call, not in
    // init: the manager is constructed even when the VHF feature is disabled,
    // and that must not spin up the audio arbiter.
    @Volatile
    private var playbackEndedHookRegistered = false
    private val playbackEndedListener: () -> Unit = {
        isStreaming.set(false)
        _currentReplayId.value = null
        _status.value = VhfStatus.IDLE
    }

    private fun ensurePlaybackEndedHook() {
        if (playbackEndedHookRegistered) return
        playbackEndedHookRegistered = true
        net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app)
            .addAlarmEndedListener(net.osmand.plus.plugins.nautical.audio.AlarmType.VHF_TRAFFIC, playbackEndedListener)
    }

    fun start() {
        stop()
        
        // Push-to-Fetch: Observe Signal K state for VHF channel changes or notifications
        pollJob = scope.launch {
            launch {
                var lastChannel: String? = null
                var lastNotifKeys: Set<String> = emptySet()
                NauticalPlugin.engine?.marineStateFlow?.collect { state ->
                    // Fetch only when the channel or a VHF notification actually
                    // changes: marine state emits about once per second, and the
                    // old presence-only check re-polled the backend on every
                    // emission for as long as a channel was set. The 30 s
                    // fallback loop below still guarantees periodic refresh.
                    val notifKeys = state.notifications.keys
                        .filter { it.startsWith("notifications.communication.vhf") }
                        .toSet()
                    if (state.vhfChannel != lastChannel || notifKeys != lastNotifKeys) {
                        lastChannel = state.vhfChannel
                        lastNotifKeys = notifKeys
                        pollBackend()
                    }
                }
            }
            
            // Fallback frequency (30s) for responsiveness when SK is not available
            while (isActive) {
                pollBackend()
                delay(30.seconds) 
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        stopAudio()
    }

    private suspend fun pollBackend() = withContext(Dispatchers.IO) {
        val rawUrl = app.settings.NAUTICAL_VHF_BACKEND_URL.get().trim()
        if (rawUrl.isEmpty()) return@withContext
        val url = if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) "http://$rawUrl" else rawUrl

        try {
            // E78: the backend-type custom-prop selects the adapter; both
            // return null on a failed poll so the shared tail below never
            // publishes a stale-or-empty history over a good one.
            val newList = if (isVhfWatchBackend()) fetchVhfWatchSegments(url) else fetchVendorRecordings(url)
            if (newList != null) {
                val sorted = newList.sortedByDescending { it.timestamp }
                    val previousLatestId = _lastTransmission.value?.id
                    _history.value = sorted
                    _errorFlow.value = null
                    
                    val latest = sorted.firstOrNull()
                    if (latest != null && latest.id != previousLatestId) {
                        _lastTransmission.value = latest
                        
                        if (app.settings.NAUTICAL_VHF_AUTO_REPLAY.get() && !isStreaming.get()) {
                            playReplay(latest)
                        }

                        // Background Notifications for ALL new transmissions
                        val plugin = NauticalPlugin.getInstance()
                        if (plugin?.application?.osmandMap?.mapView?.mapActivity == null || !plugin.isActive) {
                             val newTransmissions = if (previousLatestId == null) {
                                 listOf(latest)
                             } else {
                                 sorted.takeWhile { it.id != previousLatestId }
                             }
                             
                             newTransmissions.forEach { tx ->
                                 plugin?.notificationManager?.postCriticalNotification(
                                     "vhf_transmission_${tx.id}",
                                     app.getString(R.string.nautical_vhf_transmission_received, tx.channel ?: "??"),
                                     tx.vesselName ?: app.getString(R.string.nautical_unknown_vessel)
                                 )
                             }
                        }
                    }
            }
        } catch (e: Exception) {
            log.error("VHF Backend Poll Failed: ${e.message}")
            _errorFlow.value = e.message
        }
    }

    /**
     * E78: whether the backend-type custom-prop selects the
     * zph/signalk-vhf-watch adapter (anything else, including the prop's
     * default, is the EB4-02 recording backend).
     */
    private fun isVhfWatchBackend(): Boolean {
        return app.settings.getCustomRenderProperty(
            VHF_BACKEND_TYPE_PROP, VHF_BACKEND_TYPE_VENDOR
        ).get() == VHF_BACKEND_TYPE_VHFWATCH
    }

    /**
     * E78: the EB4-02 vendor recording backend fetch, extracted verbatim
     * from pollBackend. Returns null on a failed poll (a non-2xx sets the
     * backend-error message; a null body publishes nothing) so the shared
     * tail never overwrites a good history with a failed one.
     */
    private fun fetchVendorRecordings(url: String): List<VhfTransmission>? {
        val request = Request.Builder().url("${url.trimEnd('/')}/api/recordings").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                _errorFlow.value = app.getString(R.string.nautical_vhf_backend_error_fmt, response.code)
                return null
            }
            val body = response.body?.string() ?: return null
            val json = JSONArray(body)
            val newList = mutableListOf<VhfTransmission>()
            for (i in 0 until json.length()) {
                val obj = json.getJSONObject(i)
                val duration = obj.optInt("duration", (obj.optDouble("duration", 0.0)).toInt())
                val transcript = if (!obj.isNull("transcription")) obj.getString("transcription") else null
                newList.add(VhfTransmission(
                    id = obj.getString("id"),
                    timestamp = obj.getLong("timestamp"),
                    vesselName = if (obj.isNull("vessel_name")) null else obj.getString("vessel_name"),
                    channel = if (obj.isNull("channel")) null else obj.getString("channel"),
                    audioUrl = "${url.trimEnd('/')}/recordings/${obj.getString("filename")}",
                    durationSec = duration,
                    transcription = transcript
                ))
            }
            return newList
        }
    }

    /**
     * E78: the zph/signalk-vhf-watch replay adapter (the backend URL
     * carries the Signal K server base; every route lives under the
     * plugin's REST mount). Segment ids are numeric and the ISO startedAt
     * timestamps map through TemporalUtils; a segment without a parsable
     * start is skipped rather than sorted at the epoch. vhf-watch has no
     * vessel identity (vesselName null) and its transcription object
     * surfaces whenever any text exists. The segment summary carries no
     * playable flag, so voice and RF-only captures are listed alike.
     */
    private fun fetchVhfWatchSegments(base: String): List<VhfTransmission>? {
        val pluginBase = "${base.trimEnd('/')}/plugins/signalk-vhf-watch"
        val request = Request.Builder().url("$pluginBase/api/replay").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                _errorFlow.value = app.getString(R.string.nautical_vhf_backend_error_fmt, response.code)
                return null
            }
            val body = response.body?.string() ?: return null
            val segments = JSONObject(body).optJSONArray("segments") ?: return emptyList()
            val newList = mutableListOf<VhfTransmission>()
            for (i in 0 until segments.length()) {
                val seg = segments.getJSONObject(i)
                val startedAt = TemporalUtils.parseIso8601(seg.optString("startedAt"))
                if (startedAt <= 0) continue
                val transcript = seg.optJSONObject("transcription")
                    ?.takeIf { !it.isNull("text") }?.optString("text")?.takeIf { it.isNotEmpty() }
                newList.add(VhfTransmission(
                    id = seg.getLong("id").toString(),
                    timestamp = startedAt,
                    vesselName = null,
                    channel = seg.optString("channel").takeIf { it.isNotEmpty() },
                    audioUrl = "$pluginBase/api/replay/${seg.getLong("id")}.wav",
                    durationSec = seg.optDouble("durationSeconds", 0.0).roundToInt(),
                    transcription = transcript
                ))
            }
            return newList
        }
    }

    fun toggleLiveStream() {
        if (isStreaming.get()) {
            stopAudio()
        } else {
            var rawUrl = app.settings.NAUTICAL_VHF_BACKEND_URL.get().trim()
            if (rawUrl.isEmpty()) return
            // Normalize the backend URL (same rule as pollBackend) and parse
            // the host out of it: the old substringBeforeLast chain mangled any
            // scheme-prefixed URL into "http:/" ("http://host:8080" became
            // "http:/:8091"), and a scheme-less URL produced a host:port
            // string no player accepts as a stream.
            if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) rawUrl = "http://$rawUrl"
            if (isVhfWatchBackend()) {
                // E78: vhf-watch serves its live stream from the plugin's
                // REST mount; there is no separate streaming port.
                playStream("${rawUrl.trimEnd('/')}/plugins/signalk-vhf-watch/api/live.wav")
            } else {
                val host = rawUrl.toUri().host ?: return
                val port = app.settings.NAUTICAL_VHF_STREAMING_PORT.get()
                playStream("http://$host:$port")
            }
        }
    }

    fun playReplay(transmission: VhfTransmission) {
        stopAudio()
        ensurePlaybackEndedHook()
        _status.value = VhfStatus.REPLAYING
        _currentReplayId.value = transmission.id
        net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app)
            .dispatchAlarm(
                net.osmand.plus.plugins.nautical.audio.AlarmType.VHF_TRAFFIC,
                customUri = transmission.audioUrl.toUri(),
                loop = false
            )
        // The arbiter now reports playback completion through the
        // playback-ended listener registered above (EB4-03): the status
        // returns to IDLE when the replay finishes instead of sticking on
        // REPLAYING until the next toggle.
    }

    private fun playStream(url: String) {
        stopAudio()
        ensurePlaybackEndedHook()
        isStreaming.set(true)
        _status.value = VhfStatus.LIVE
        net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app)
            .dispatchAlarm(
                net.osmand.plus.plugins.nautical.audio.AlarmType.VHF_TRAFFIC,
                customUri = url.toUri(),
                loop = true
            )
    }

    fun stopAudio() {
        isStreaming.set(false)
        _currentReplayId.value = null
        _status.value = VhfStatus.IDLE
        net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app)
            .stopAlarm(net.osmand.plus.plugins.nautical.audio.AlarmType.VHF_TRAFFIC)
    }

    fun onDestroy() {
        stop()
        if (playbackEndedHookRegistered) {
            net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app)
                .removeAlarmEndedListener(net.osmand.plus.plugins.nautical.audio.AlarmType.VHF_TRAFFIC, playbackEndedListener)
        }
        scope.cancel()
    }
}
