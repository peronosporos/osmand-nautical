package net.osmand.plus.plugins.nautical.engine

/**
 * Single source of truth for deriving depth below keel from a transducer
 * reading (EB3-03, accepted 2026-12-18).
 *
 * Authority chain, highest first:
 * 1. A server-provided environment.depth.belowKeel value is used as-is
 *    (the delta parser sets it directly and nothing here overwrites it).
 * 2. The server META offset for environment.depth.belowTransducer is
 *    physical sensor metadata from the boat, so it outranks local tuning.
 * 3. The plugin's NAUTICAL_KEEL_OFFSET (manual calibration) is the fallback.
 *
 * The old draft-subtraction fallback (belowTransducer - vesselDraft) is
 * intentionally gone: it silently changed the datum (it assumes a
 * waterline-based transducer reading) and disagreed with the broker path on
 * the same update. Users with no offset configured now see no derived keel
 * depth (n/a) instead of a draft-derived estimate - an explicit, accepted
 * behavior change.
 */
object KeelDepthDerivation {

    const val DEPTH_BELOW_TRANSDUCER_PATH = "environment.depth.belowTransducer"
    const val META_OFFSET_KEY = "offset"

    /**
     * Returns the server META offset for the transducer path in SI meters,
     * or null when the server has not provided sensor metadata.
     */
    fun metaOffset(pathMeta: Map<String, Map<String, @kotlinx.serialization.Contextual Any>>?): Double? =
        (pathMeta?.get(DEPTH_BELOW_TRANSDUCER_PATH)?.get(META_OFFSET_KEY) as? Number)?.toDouble()

    /**
     * Derives depth below keel from a below-transducer reading using the
     * authority chain: the server META offset when present, otherwise the
     * plugin's manual keel offset.
     */
    fun belowKeel(belowTransducer: Double, metaOffset: Double?, pluginKeelOffset: Double): Double =
        belowTransducer + (metaOffset ?: pluginKeelOffset)
}
