package net.osmand.plus.plugins.nautical.raster

import android.os.SystemClock

/**
 * Per-tile negative-result throttle (E65).
 *
 * The raster tile layers launch their fetch from the draw path: a
 * tile that is missing from the archive (a hole), fails to decode, or
 * answers non-2xx never enters the bitmap cache, so the draw path
 * relaunches the same SQLite read or HTTP request on EVERY frame for
 * as long as the hole stays visible. This class remembers recently
 * failed tile keys and suppresses re-fetches until a retry deadline
 * passes, turning the per-frame storm (up to one request per visible
 * hole per frame, 30-60 frames per second) into at most one retry per
 * [retryMs] per visible hole.
 *
 * All methods are individually synchronized; the layer fetch paths
 * already serialize on their in-flight monitor, and no caller holds
 * this class's monitor while acquiring another lock.
 *
 * Honest limitations, deliberate: the entry cap is a clear-all (the
 * map restarts empty rather than keeping the newest entries), which
 * trades a brief re-probe of visible holes for strictly bounded
 * memory; a cleared or aged-out hole is re-requested once and
 * re-marked, so the worst case after a cap clear is one extra fetch
 * per visible hole. Invalidation is the caller's job: layers clear
 * the throttle wherever they evict the tile cache (source set
 * changes, chart selection changes, teardown), because a hole in a
 * replaced or re-imported archive may no longer be a hole.
 */
class TileHoleThrottle(
    private val retryMs: Long = DEFAULT_RETRY_MS,
    private val maxEntries: Int = MAX_ENTRIES
) {

    private val holeRetryAt = HashMap<String, Long>()

    /**
     * True while [key] is a recently failed tile still inside its
     * retry window. Expired entries are removed here so the next
     * fetch proceeds.
     */
    @Synchronized fun isThrottled(key: String): Boolean {
        val retryAt = holeRetryAt[key] ?: return false
        if (SystemClock.elapsedRealtime() < retryAt) return true
        holeRetryAt.remove(key)
        return false
    }

    /**
     * Records a negative result (no tile, undecodable tile, or an
     * exception); the key is not fetchable again before
     * now + [retryMs].
     */
    @Synchronized fun mark(key: String) {
        if (holeRetryAt.size >= maxEntries) holeRetryAt.clear()
        holeRetryAt[key] = SystemClock.elapsedRealtime() + retryMs
    }

    /** Drops all entries; call wherever the tile cache is evicted. */
    @Synchronized fun clear() {
        holeRetryAt.clear()
    }

    companion object {

        /**
         * Retry cadence: once per 15 s per visible hole instead of
         * once per draw frame; short enough that a server-side chart
         * update appears within seconds of the cadence, long enough
         * to remove the per-frame request storm.
         */
        private const val DEFAULT_RETRY_MS = 15_000L

        /**
         * Bounded memory: 512 keys is far above any realistic
         * viewport's tile count, so the clear-all cap fires only
         * after panning across many holed regions.
         */
        private const val MAX_ENTRIES = 512
    }
}
