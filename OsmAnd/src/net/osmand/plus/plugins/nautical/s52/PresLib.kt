package net.osmand.plus.plugins.nautical.s52

import android.content.Context
import net.osmand.plus.R

/**
 * Loads and caches the bundled IHO Presentation Library digital annex
 * (EB5-11 full PLIB port, Phase 1). The .dai ships as
 * res/raw/preslib_e4_0_0.dai and is parsed once, lazily (~470 KB, a few tens
 * of ms); failures are remembered and callers fall back to the legacy
 * presentation (honest degradation, never a crash, never a re-parse storm).
 */
object PresLib {

    @Volatile
    private var cached: PresLibData? = null

    @Volatile
    private var failed = false

    fun get(context: Context?): PresLibData? {
        cached?.let { return it }
        if (context == null || failed) return null
        synchronized(this) {
            cached?.let { return it }
            if (failed) return null
            return try {
                val text = context.resources.openRawResource(R.raw.preslib_e4_0_0)
                    .bufferedReader(Charsets.ISO_8859_1).use { it.readText() }
                val parsed = PresLibParser.parse(text)
                cached = parsed
                parsed
            } catch (e: Exception) {
                failed = true
                null
            }
        }
    }
}
