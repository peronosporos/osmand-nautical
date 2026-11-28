package net.osmand.plus.plugins.nautical.ui.sail

/**
 * Pure reef-selection policy for the sail inventory, extracted in the U41
 * round so the adapter honors the sail's maxReefs metadata (Signal K
 * sails.inventory meta.max, or the built-in default of 3 for the mainsail)
 * instead of always offering the full 0..3 range.
 */
object SailReefs {

    /** Reef buttons the inventory layout can show (0, 1, 2, 3). */
    const val MAX_UI_REEFS = 3

    /** Default reef capacity when a sail carries no maxReefs metadata. */
    const val DEFAULT_MAX_REEFS = 3

    /**
     * The effective reef capacity of a sail, clamped to what the UI can
     * display. A null maxReefs means "unknown", which keeps the historic
     * default of 3; a maxReefs of 0 means the sail is not reefable.
     */
    fun effectiveMaxReefs(maxReefs: Int?): Int {
        val raw = maxReefs ?: DEFAULT_MAX_REEFS
        return raw.coerceIn(0, MAX_UI_REEFS)
    }

    /**
     * The reef count to show as selected: the sail's current reefs clamped
     * into its own capacity, so metadata that contradicts the UI (e.g.
     * reefs = 3 with maxReefs = 2) displays honestly instead of silently
     * selecting a nonexistent button.
     */
    fun clampReefs(reefs: Int?, maxReefs: Int?): Int {
        return (reefs ?: 0).coerceIn(0, effectiveMaxReefs(maxReefs))
    }

    /**
     * Whether the reef selector should be visible at all: only for sails
     * with at least one possible reef.
     */
    fun isSelectorVisible(maxReefs: Int?): Boolean {
        return effectiveMaxReefs(maxReefs) >= 1
    }
}
