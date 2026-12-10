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
import org.json.JSONArray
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
 */
class NauticalVhfManager(private val app: OsmandApplication) {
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
            val request = Request.Builder().url("${url.trimEnd('/')}/api/recordings").build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: return@use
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
                } else {
                    _errorFlow.value = app.getString(R.string.nautical_vhf_backend_error_fmt, response.code)
                }
            }
        } catch (e: Exception) {
            log.error("VHF Backend Poll Failed: ${e.message}")
            _errorFlow.value = e.message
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
            val host = rawUrl.toUri().host ?: return
            val port = app.settings.NAUTICAL_VHF_STREAMING_PORT.get()
            playStream("http://$host:$port")
        }
    }

    fun playReplay(transmission: VhfTransmission) {
        stopAudio()
        ensurePlaybackEndedHook()
        _status.value = VhfStatus.REPLAYING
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
