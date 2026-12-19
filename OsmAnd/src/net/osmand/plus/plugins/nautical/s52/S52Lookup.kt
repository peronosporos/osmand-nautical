package net.osmand.plus.plugins.nautical.s52

/**
 * The S-52 lookup procedure (EB5-11 full PLIB port, Phase 1): given the
 * object class and its attributes, select the lookup-table entry.
 *
 * Matching per the Presentation Library: entries are tried in file order;
 * an entry matches when every attribute condition is satisfied (equal value,
 * or the "" / "?" condition forms that require the attribute to be present
 * with any value); attribute-less entries are the class defaults and only
 * apply when no conditioned entry matches; the '######' any-class entries
 * carry the QUESMRK fallback. Entries that delegate to conditional
 * symbology procedures (CS(...) instructions) are found like any other -
 * the caller decides whether to act on them (this phase keeps them on the
 * legacy presentation path until their procedures are ported).
 */
object S52Lookup {

    /**
     * Finds the best lookup entry for [className] in [table]; null when the
     * table or class is absent (the caller falls back to legacy styling).
     */
    fun findEntry(
        data: PresLibData,
        table: String,
        className: String,
        attributes: Map<String, String>?
    ): S52LookupEntry? {
        val byClass = data.lookups[table] ?: return null
        val entries = byClass[className] ?: byClass["######"] ?: return null
        var defaultEntry: S52LookupEntry? = null
        for (entry in entries) {
            if (entry.attributeConditions.isEmpty()) {
                if (defaultEntry == null) defaultEntry = entry
                continue
            }
            if (matches(entry.attributeConditions, attributes)) return entry
        }
        return defaultEntry
    }

    private fun matches(conditions: Map<String, String>, attributes: Map<String, String>?): Boolean {
        for ((label, expected) in conditions) {
            val actual = attributes?.get(label) ?: return false
            if (expected.isEmpty() || expected == "?") continue
            if (!valueMatches(actual, expected)) return false
        }
        return true
    }

    private fun valueMatches(actual: String, expected: String): Boolean {
        if (actual == expected) return true
        // S-57 multi-value attributes ("3,4") match when the expected value
        // is one of the list members.
        for (part in actual.split(',')) {
            if (part.trim() == expected) return true
        }
        return false
    }
}
