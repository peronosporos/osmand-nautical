package net.osmand.plus.plugins.nautical.replay

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.osmand.PlatformUtil
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Utility to record raw NMEA sentences to disk with UTC timestamps.
 * Ensures all data is flushed before closing.
 */
class NmeaStreamRecorder(
    private val storageDir: File,
    private val scope: CoroutineScope
) : java.lang.AutoCloseable {
    private val log = PlatformUtil.getLog(NmeaStreamRecorder::class.java)
    private var consumerJob: Job? = null
    private var sentenceChannel: Channel<String>? = null

    private val _isRecording = MutableStateFlow(false)
    val isRecording = _isRecording.asStateFlow()

    private val _currentFile = MutableStateFlow<String?>(null)
    val currentFile = _currentFile.asStateFlow()

    fun startRecording(name: String) {
        if (_isRecording.value) return

        if (!storageDir.exists()) storageDir.mkdirs()

        val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val timestamp = sdf.format(Date())
        val filename = "${name}_$timestamp.nmea.log"
        val file = File(storageDir, filename)

        try {
            val sink = FileSystem.SYSTEM.sink(file.absolutePath.toPath()).buffer()
            // Per-session channel: closing it in stopRecording drains the queue,
            // then the consumer flushes and closes the sink. A single shared
            // channel could never signal that a session ended, so the final
            // flush (up to 50 buffered sentences) never reached disk and the
            // file handle stayed open until the next session replaced the sink.
            val channel = Channel<String>(
                capacity = 5000,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
            sentenceChannel = channel
            consumerJob = scope.launch(Dispatchers.IO) {
                var count = 0
                var lastFlush = System.currentTimeMillis()
                try {
                    for (sentence in channel) {
                        val now = System.currentTimeMillis()
                        sink.writeUtf8("[$now] $sentence\n")
                        count++

                        if (count >= 50 || (now - lastFlush) > 2000) {
                            sink.flush()
                            count = 0
                            lastFlush = now
                        }
                    }
                } catch (e: Exception) {
                    if (e !is CancellationException) {
                        log.error("Error writing NMEA sentence", e)
                    }
                } finally {
                    try {
                        sink.flush()
                        sink.close()
                    } catch (e: Exception) {
                        log.error("Error closing NMEA sink", e)
                    }
                    log.info("NMEA sink closed and flushed.")
                }
            }
            _isRecording.value = true
            _currentFile.value = file.name
            log.info("Started recording NMEA to ${file.absolutePath}")
        } catch (e: Exception) {
            log.error("Failed to start NMEA recording", e)
            _isRecording.value = false
            _currentFile.value = null
        }
    }

    fun recordSentence(sentence: String) {
        if (!_isRecording.value) return
        val sent = sentenceChannel?.trySend(sentence) ?: return
        if (sent.isFailure) {
            log.warn("NMEA recording channel full. Dropping sentence.")
        }
    }

    fun stopRecording() {
        if (!_isRecording.value) return

        _isRecording.value = false
        _currentFile.value = null
        // Close the session channel: the consumer drains any queued sentences,
        // then flushes and closes the sink in its finally block.
        sentenceChannel?.close()
        sentenceChannel = null
    }

    override fun close() {
        stopRecording()
    }
}
