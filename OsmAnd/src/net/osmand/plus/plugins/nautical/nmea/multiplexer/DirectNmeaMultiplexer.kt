package net.osmand.plus.plugins.nautical.nmea.multiplexer

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.osmand.PlatformUtil
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.nmea.connection.ConnectionState
import net.osmand.plus.plugins.nautical.nmea.connection.NmeaTransport
import net.osmand.plus.plugins.nautical.nmea.parser.NmeaSentenceParser
import net.osmand.plus.plugins.nautical.nmea.parser.AisDecoder
import net.osmand.plus.plugins.nautical.replay.NmeaPlaybackEngine
import net.osmand.plus.plugins.nautical.replay.NmeaStreamRecorder
import net.osmand.plus.plugins.nautical.service.SailingDataAggregator

import net.osmand.plus.plugins.nautical.hazard.engine.NavtexMessageDecoder
import net.osmand.plus.plugins.nautical.hazard.engine.NavtexSentenceParser
import net.osmand.plus.plugins.nautical.hazard.data.NavtexRepository

/**
 * Multiplexer that bridges raw NMEA streams into the SailingDataAggregator.
 * Uses a Channel to ensure sequential, atomic processing of sentences from multiple sources.
 */
class DirectNmeaMultiplexer(
    private val app: OsmandApplication,
    val aggregator: SailingDataAggregator,
    private val scope: CoroutineScope,
    private val parser: NmeaSentenceParser = NmeaSentenceParser(app),
    private val navtexRepo: NavtexRepository? = null
) {
    private val log = PlatformUtil.getLog(DirectNmeaMultiplexer::class.java)
    private val activeClients = mutableListOf<NmeaTransport>()
    private val collectionJobs = mutableMapOf<NmeaTransport, Job>()
    private val statusJobs = mutableMapOf<NmeaTransport, Job>()
    // Buffer assembly state for the NAVTEX raw-text path, keyed by transport.
    // The sentence worker (Dispatchers.Default) getOrPuts entries here WITHOUT the
    // management mutex, while start/stop/stopAll remove and clear entries with it,
    // and emergencyShutdown clears without any lock at all; the container scope is
    // a Default dispatcher, so these run on different pool threads. A plain
    // mutableMapOf is therefore mutated concurrently; ConcurrentHashMap makes the
    // put/remove/clear operations atomic against each other (each individual
    // StringBuilder keeps a single writer: the sequential worker loop).
    private val transportBuffers = java.util.concurrent.ConcurrentHashMap<NmeaTransport, StringBuilder>()
    private val mutex = Mutex()
    var recorder: NmeaStreamRecorder? = null
    
    // Channel for incoming sentences to ensure sequential processing
    private var sentenceChannel = Channel<Pair<NmeaTransport?, String>>(
        capacity = 5000,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var workerJob: Job? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected = _isConnected.asStateFlow()

    init {
        startWorker()
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun startWorker() {
        if (sentenceChannel.isClosedForSend) {
            sentenceChannel = Channel(
                capacity = 5000,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
        }
        workerJob?.cancel()
        workerJob = scope.launch(Dispatchers.Default) {
            for ((transport, sentence) in sentenceChannel) {
                try {
                    processSentence(transport, sentence)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    PlatformUtil.getLog(DirectNmeaMultiplexer::class.java).error("NMEA Worker: Error processing sentence: ${e.message}", e)
                }
            }
        }
    }

    var deltaConsumer: ((net.osmand.plus.plugins.nautical.network.DeltaMessage) -> Unit)? = null

    private suspend fun processSentence(transport: NmeaTransport?, sentence: String) {
        log.debug("NMEA RX [${transport?.javaClass?.simpleName ?: "Unknown"}]: $sentence")
        // FEEDBACK LOOP PREVENTION: Do not record replayed sentences
        if (transport !is NmeaPlaybackEngine) {
            recorder?.recordSentence(sentence)
        }

        // Pass to NAVTEX decoder if it looks like ASCII block
        if (transport != null) {
            val buffer = transportBuffers.getOrPut(transport) { StringBuilder() }
            val isNmeaSentence = sentence.startsWith("$") || sentence.startsWith("!")
            if (isNmeaSentence) {
                // NMEA-formatted sentences must never be appended to an
                // open raw-text block, or they pollute the message body.
                // Proprietary NAVTEX sentences ($CRRXO/$CZCX text,
                // $GPNVT position) carry the bulletin in their fields
                // instead of ASCII lines, so route them through the
                // sentence parser; anything else falls through to the
                // regular NMEA/AIS handling below.
                NavtexSentenceParser.parseNmeaSentence(sentence)?.let { msg ->
                    navtexRepo?.upsertMessage(msg)
                }
            } else if (sentence.contains("ZCZC")) {
                // A ZCZC header always starts a fresh block, discarding any
                // incomplete previous one.
                buffer.setLength(0)
                buffer.append(sentence)
                if (sentence.contains("NNNN")) {
                    // Short broadcasts can carry the header and the
                    // terminator in the same sentence; flush immediately or
                    // the block would never be decoded.
                    NavtexMessageDecoder.decode(buffer.toString())?.let { msg ->
                        navtexRepo?.upsertMessage(msg)
                    }
                    buffer.setLength(0)
                }
            } else if (buffer.isNotEmpty()) {
                buffer.append("\n").append(sentence)
                if (sentence.contains("NNNN")) {
                    NavtexMessageDecoder.decode(buffer.toString())?.let { msg ->
                        navtexRepo?.upsertMessage(msg)
                    }
                    buffer.setLength(0)
                }
            }
        }

        parser.parse(sentence)?.let { delta ->
            aggregator.handleDelta(delta)
            deltaConsumer?.invoke(delta) ?: net.osmand.plus.plugins.nautical.NauticalPlugin.engine?.handleDelta(delta)
        }
        
        AisDecoder.decode(sentence)?.let { delta ->
            aggregator.handleDelta(delta)
            // Bridge NMEA AIS data to the Nautical AIS Manager via SignalKEngine
            deltaConsumer?.invoke(delta) ?: net.osmand.plus.plugins.nautical.NauticalPlugin.engine?.handleDelta(delta)
        }
    }

    fun processSentence(sentence: String) {
        sentenceChannel.trySend(Pair(null, sentence))
    }

    /**
     * EB2-14: this multiplexer's parser sentence-quality counters, for the
     * diagnostics surface. The parser only ever sees direct-NMEA traffic:
     * "no sentences seen" means the direct feed is not in use, not a
     * zero-error reading.
     */
    fun sentenceQualityStats() = parser.sentenceQualityStats()

    suspend fun injectSentence(sentence: String, transport: NmeaTransport? = null) {
        processSentence(transport, sentence)
    }

    fun start(client: NmeaTransport) {
        log.info("NMEA Multiplexer: Starting transport ${client.javaClass.simpleName}")
        scope.launch {
            mutex.withLock {
                // stopAll() cancels the worker and closes the sentence channel; a
                // subsequent source switch must resurrect the pipeline, or every
                // sentence send would silently throw into the closed channel and
                // no transport data would ever reach processing again.
                if (sentenceChannel.isClosedForSend) startWorker()
                if (activeClients.contains(client)) return@withLock
                // A re-attach creates a new client object for a device that may still
                // have an active transport; retire the previous instance instead of
                // stacking duplicate connection jobs on the same hardware.
                val duplicateDeviceId = client.deviceId
                if (duplicateDeviceId != null) {
                    activeClients.filter { it.deviceId == duplicateDeviceId }.forEach { previous ->
                        log.info("NMEA Multiplexer: replacing stale transport for device $duplicateDeviceId")
                        removeClientLocked(previous)
                    }
                }
                activeClients.add(client)
                
                collectionJobs[client] = scope.launch {
                    var count = 0
                    var lastReset = System.currentTimeMillis()
                    val isPlayback = client is NmeaPlaybackEngine
                    val maxSentencesPerSec = if (isPlayback) 5000 else 500
                    
                    client.dataStream.collect { sentence ->
                        val now = System.currentTimeMillis()
                        if (now - lastReset > 1000) {
                            count = 0
                            lastReset = now
                        }
                        
                        if (count < maxSentencesPerSec) {
                            // Send to channel for sequential processing
                            sentenceChannel.send(client to sentence)
                            count++
                        } else if (count == maxSentencesPerSec) {
                            if (!isPlayback) {
                                PlatformUtil.getLog(DirectNmeaMultiplexer::class.java)
                                    .warn("Rate limit exceeded for client: ${client.javaClass.simpleName}. Dropping sentences until next second.")
                            }
                            count++
                        }
                    }
                }
                
                statusJobs[client] = scope.launch {
                    client.connectionState.collect {
                        // Aggregate connection status: connected if ANY client is connected
                        mutex.withLock {
                            _isConnected.value = activeClients.any { it.connectionState.value == ConnectionState.CONNECTED }
                        }
                    }
                }
                
                client.connect()
                log.info("NMEA Multiplexer: Transport ${client.javaClass.simpleName} connected/initiated.")
            }
        }
    }

    /**
     * Caller must hold [mutex]. Cancels the client's jobs and drops it from all
     * tracking structures.
     */
    private fun removeClientLocked(client: NmeaTransport) {
        client.disconnect()
        collectionJobs[client]?.cancel()
        collectionJobs.remove(client)
        statusJobs[client]?.cancel()
        statusJobs.remove(client)
        activeClients.remove(client)
        transportBuffers.remove(client)
    }

    fun stop(client: NmeaTransport) {
        log.info("NMEA Multiplexer: Stopping transport ${client.javaClass.simpleName}")
        scope.launch {
            mutex.withLock {
                removeClientLocked(client)
                _isConnected.value = activeClients.any { it.connectionState.value == ConnectionState.CONNECTED }
            }
        }
    }

    /**
     * Retires every active transport bound to the given physical device id
     * (e.g. a USB device that was just unplugged).
     */
    fun stopMatchingDevice(deviceId: String) {
        log.info("NMEA Multiplexer: Stopping transports for device $deviceId")
        scope.launch {
            mutex.withLock {
                activeClients.filter { it.deviceId == deviceId }.forEach { removeClientLocked(it) }
                _isConnected.value = activeClients.any { it.connectionState.value == ConnectionState.CONNECTED }
            }
        }
    }

    fun stop() {
        stopAll()
    }

    fun stopAll() {
        scope.launch {
            mutex.withLock {
                activeClients.toList().forEach { client ->
                    client.disconnect()
                    collectionJobs[client]?.cancel()
                    statusJobs[client]?.cancel()
                }
                collectionJobs.clear()
                statusJobs.clear()
                activeClients.clear()
                transportBuffers.clear()
                _isConnected.value = false
                workerJob?.cancel()
                sentenceChannel.close()
            }
        }
    }

    /**
     * Synchronous emergency cleanup for all active NMEA clients.
     */
    fun emergencyShutdown() {
        // We iterate directly over activeClients without mutex lock 
        // because we are in a crash state and want to avoid potential deadlocks.
        activeClients.forEach { it.emergencyShutdown() }
        transportBuffers.clear()
    }
}
