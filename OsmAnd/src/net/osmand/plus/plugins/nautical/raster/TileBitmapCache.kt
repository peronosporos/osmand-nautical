package net.osmand.plus.plugins.nautical.raster

import android.graphics.Bitmap
import androidx.collection.LruCache

/**
 * Byte-budgeted LruCache for decoded chart tiles (EB8-06).
 *
 * The raster layers previously cached a fixed COUNT of bitmaps (256),
 * so 256 ARGB tiles could hold roughly 64 MB of decoded pixels per
 * layer with no bound tied to the actual heap. This subclass sizes
 * every entry by its true allocation (Bitmap.byteCount) so eviction
 * is driven by memory, not by tile count: the budget is derived once
 * from the app heap (1/64 of Runtime.maxMemory, capped at 32 MB per
 * layer), which bounds the four chart-tile layers (Signal K raster,
 * Signal K PMTiles, local PMTiles, local MBTiles) combined at 1/16
 * of the heap. sizeOf returns KB because maxSize is given in KB.
 *
 * Honest limitations, deliberate: a single decoded tile larger than
 * the whole budget is inserted and immediately evicted by LruCache's
 * own trim, so it is re-decoded on every fetch (chart tiles are
 * 256-512 px, far below the smallest realistic budget); bitmaps are
 * never recycled by the layers (the cache owns them), so byteCount
 * is always safe to read.
 */
class TileBitmapCache(maxSizeBytes: Long) :
    LruCache<String, Bitmap>((maxSizeBytes / 1024).coerceAtLeast(1).toInt()) {

    override fun sizeOf(key: String, value: Bitmap): Int {
        // Entry size in KB, matching the KB-based maxSize.
        return (value.byteCount / 1024).coerceAtLeast(1)
    }

    companion object {

        private const val MAX_BUDGET_BYTES = 32L * 1024 * 1024

        /**
         * Deterministic per-layer budget: 1/64 of the app heap, capped
         * at 32 MB. Each of the four chart-tile layers owns one cache,
         * so the worst case together stays at 1/16 of the heap.
         */
        @JvmStatic
        fun defaultBudgetBytes(): Long =
            (Runtime.getRuntime().maxMemory() / 64).coerceAtMost(MAX_BUDGET_BYTES)
    }
}
