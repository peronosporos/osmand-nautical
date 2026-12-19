package net.osmand.plus.plugins.nautical.s52

/**
 * The S-52 lookup procedure (EB5-11 full PLIB port, Phase 1): given the
 * object class and its attributes, select the lookup-table entry.
 *
 * Matching per the Presentation Library: entries are tried in file order;
 * an entry matches when every attribute condition is satisfied; the
 * attribute-less entries are the class defaults and only apply when no
 * conditioned entry matches; the '######' any-class entries carry the
 * QUESMRK fallback.
 *
 * Condition value semantics (settled in Phase 4 from the .dai's own data,
 * correcting the Phase 1 approximation that treated both forms as
 * present-any): an empty value means the attribute must be PRESENT with
 * any value, while "?" means the attribute must be ABSENT. The evidence:
 * the only two '?'-conditioned entries in the file are the DEPARE
 * DRVAL1?/DRVAL2? entries, whose instructions are the no-depth-data
 * presentation (AC(NODTA);AP(PRTSUR01)...), which can only be intended for
 * a depth area WITHOUT depth values; conversely the OBSTRN VALSOU ''
 * condition (present-any) drives the VALSOU-dependent obstruction entries.
 * The Phase 1 misreading was latent only: no SIMPLIFIED-table entry (the
 * only consumer of Phases 1-3) carries a '?' condition.
 */
object S52Lookup {

    /**
     * Finds the best lookup entry for [className] in [table]; null when the
     * table or class is absent (the caller falls back to legacy styling).
     *
     * [allowAnyClassFallback]: when false, the '######' any-class entry is
     * not used (Phase 4 area handling suppresses the QUESMRK centroid stamp
     * for meta classes; points and lines keep the S-52 fallback).
     */
    fun findEntry(
        data: PresLibData,
        table: String,
        className: String,
        attributes: Map<String, String>?,
        allowAnyClassFallback: Boolean = true
    ): S52LookupEntry? {
        val byClass = data.lookups[table] ?: return null
        val entries = byClass[className]
            ?: (if (allowAnyClassFallback) byClass["######"] else null)
            ?: return null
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
            val actual = attributes?.get(label)
            if (expected == "?") {
                // The '?' form: the attribute must be absent (see the KDoc
                // for the data-internal evidence).
                if (actual != null) return false
                continue
            }
            if (actual == null) return false
            if (expected.isEmpty()) continue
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

    /**
     * EB5-11 Phase 5: the display-category filter. The mariner selects one
     * of the three S-52 display categories (BASE / STANDARD / OTHER); an
     * entry is visible when its DISC category is included:
     *  - BASE shows only DISPLAYBASE (the essentials for safe navigation);
     *  - STANDARD adds STANDARD;
     *  - OTHER (the plugin default) shows everything.
     * The 'MARINERS ...' DISC tags mark entries that a full ECDIS lets the
     * mariner switch on individually; this port has no per-object mariner
     * selection UI, so they are counted as their base category
     * (documented approximation). An unknown category value never hides
     * anything (fail-open, preserving the plugin's legacy behavior for
     * misconfigured settings), and neither does a blank entry category
     * (see the E54b verification note at the implementation).
     */
    fun isCategoryVisible(entryDisplayCategory: String, selectedCategory: String): Boolean {
        // E54b verification fix: the .dai's 23 blank-DISC entries (census:
        // BRIDGE, DAMCON, GRIDRN, PIPSOL, RAPIDS, ROADWY, RUNWAY, TUNNEL,
        // WATFAL and TOPMAR point entries, SLOGRD areas, DEPARE/M_SREL
        // lines) all carry blank ATTC and blank INST too - they are "no
        // presentation in this mode" placeholders, not category
        // assignments. Hiding features on them would fabricate category
        // data the file does not state, so a blank category never hides.
        if (entryDisplayCategory.isBlank()) return true
        return when (selectedCategory) {
            "BASE" -> entryDisplayCategory == "DISPLAYBASE"
            "STANDARD" -> entryDisplayCategory == "DISPLAYBASE" ||
                    entryDisplayCategory == "STANDARD" ||
                    entryDisplayCategory == "MARINERS STANDARD"
            else -> true
        }
    }
}
