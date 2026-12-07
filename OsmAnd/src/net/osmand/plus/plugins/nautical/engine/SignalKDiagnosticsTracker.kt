package net.osmand.plus.plugins.nautical.engine

import java.util.Locale

/**
 * Pure bookkeeping for the Signal K diagnostics screen: per-path update
 * rates (Hz), last-update timestamps, and dropout counters, sampled from
 * the engine's [MarineState] timestamp map.
 *
 * Semantics, kept honest for the diagnostics user:
 *  - A rate is measured over the last completed sample interval of at
 *    least [SAMPLE_INTERVAL_MS]. Paths that saw no update during an
 *    interval are reported at 0.0 Hz, not at their last measured rate,
 *    so a stopped feed never looks alive.
 *  - A dropout is counted when a path jumps forward by more than
 *    [DROPOUT_GAP_MS] between two consecutive observations.
 *  - The first [observe] call only initializes the sample clock; rates
 *    become available after the first completed interval.
 *
 * The class holds no Android dependencies so the semantics can be
 * verified in plain JVM unit tests. The hosting fragment snapshots and
 * restores the counters across configuration changes.
 */
class SignalKDiagnosticsTracker {

    private val pathUpdateCounts = mutableMapOf<String, Int>()
    private val pathLastUpdate = mutableMapOf<String, Long>()
    private val pathDropouts = mutableMapOf<String, Int>()
    private val pathHzRates = mutableMapOf<String, Double>()
    private var lastSampleTimeMs: Long = -1L

    fun observe(timestamps: Map<String, Long>, nowMs: Long) {
        if (lastSampleTimeMs < 0L) {
            lastSampleTimeMs = nowMs
        }
        timestamps.forEach { (path, ts) ->
            val prevTs = pathLastUpdate[path]
            if (prevTs != null && ts != prevTs) {
                if (ts - prevTs > DROPOUT_GAP_MS) {
                    pathDropouts[path] = (pathDropouts[path] ?: 0) + 1
                }
                pathUpdateCounts[path] = (pathUpdateCounts[path] ?: 0) + 1
            }
            pathLastUpdate[path] = ts
        }
        val dt = (nowMs - lastSampleTimeMs) / 1000.0
        if (dt >= SAMPLE_INTERVAL_SEC) {
            val paths = pathHzRates.keys + pathUpdateCounts.keys
            for (path in paths) {
                pathHzRates[path] = (pathUpdateCounts[path] ?: 0) / dt
            }
            pathUpdateCounts.clear()
            lastSampleTimeMs = nowMs
        }
    }

    /** Last measured update rate in Hz, 0.0 when the path is unknown or idle. */
    fun rateFor(path: String): Double = pathHzRates[path] ?: 0.0

    /** Last update timestamp in ms, null when the path was never observed. */
    fun lastUpdateFor(path: String): Long? = pathLastUpdate[path]

    /** Number of dropouts counted for the path so far. */
    fun dropoutCount(path: String): Int = pathDropouts[path] ?: 0

    /** Age of the last update in seconds, negative when the path was never observed. */
    fun ageSecondsFor(path: String, nowMs: Long): Double {
        val ts = pathLastUpdate[path] ?: return -1.0
        if (ts <= 0L) return -1.0
        return ((nowMs - ts) / 1000.0).coerceAtLeast(0.0)
    }

    /** Copy of the accumulated dropout counters, for persistence across configuration changes. */
    fun dropoutsSnapshot(): Map<String, Int> = pathDropouts.toMap()

    /** Copy of the last-update timestamps, for persistence across configuration changes. */
    fun lastUpdatesSnapshot(): Map<String, Long> = pathLastUpdate.toMap()

    /** Copy of the last measured rates, for persistence across configuration changes. */
    fun ratesSnapshot(): Map<String, Double> = pathHzRates.toMap()

    /** Restores counters previously captured with the snapshot methods. */
    fun restore(dropouts: Map<String, Int>, lastUpdates: Map<String, Long>, rates: Map<String, Double>) {
        pathDropouts.putAll(dropouts)
        pathLastUpdate.putAll(lastUpdates)
        pathHzRates.putAll(rates)
        lastSampleTimeMs = -1L
    }

    /**
     * Stable, English, support-grade summary lines for every path ever
     * observed, matching the language of the rest of the exported
     * diagnostic log. Each line is a plain technical record, not a
     * localized UI string.
     */
    fun exportMetricsLines(nowMs: Long): List<String> {
        return pathLastUpdate.keys.sorted().map { path ->
            val ts = pathLastUpdate[path]
            if (ts == null || ts <= 0L) {
                "$path: no telemetry received"
            } else {
                val ageSec = ((nowMs - ts) / 1000.0).coerceAtLeast(0.0)
                val staleMark = if (ageSec > STALE_AGE_SEC) " (stale)" else ""
                "%s: rate %.1f Hz, age %.1fs%s, dropouts %d".format(
                    Locale.US, path, rateFor(path), ageSec, staleMark, dropoutCount(path)
                )
            }
        }
    }

    companion object {
        const val DROPOUT_GAP_MS = 3000L
        const val SAMPLE_INTERVAL_SEC = 1.0
        const val STALE_AGE_SEC = 5.0
    }
}
