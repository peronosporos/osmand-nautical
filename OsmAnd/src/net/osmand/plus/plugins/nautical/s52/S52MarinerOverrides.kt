package net.osmand.plus.plugins.nautical.s52

import net.osmand.plus.OsmandApplication

/**
 * The mariner's per-object-class display overrides (E62): the user's
 * per-class Always/Never decisions from the ENC manager's "Mariner's
 * object display" sheet, persisted through the custom-render-property
 * channel (the precedented in-plugin channel; every REGISTERED
 * preference lives in the read-only OsmandSettings).
 *
 * Encoding: a comma-separated list of "ACRONYM=SHOW" or
 * "ACRONYM=HIDE" pairs (e.g. "DEPARE=HIDE,SOUNDG=SHOW"). Parsing is
 * deliberately tolerant: blank or malformed entries are skipped,
 * unknown state words fall back to AUTO, and a duplicate acronym
 * keeps the last occurrence. The map holds only non-AUTO decisions;
 * a class without an entry keeps the Phase 5 display-category rules.
 *
 * The stylizer consults the map before the display-category filter:
 * HIDE hides the class under every category selection, SHOW bypasses
 * the category filter (a forced show under BASE/STANDARD), AUTO
 * changes nothing.
 */
object S52MarinerOverrides {

    /** E62: custom-prop key for the mariner's per-object-class overrides. */
    const val MARINER_OBJECTS_PROPERTY = "nauticalS52MarinerObjects"

    /** The per-class display decision: AUTO follows the display-category rules. */
    enum class Override { AUTO, SHOW, HIDE }

    fun parse(raw: String): Map<String, Override> {
        val out = mutableMapOf<String, Override>()
        for (entry in raw.split(',')) {
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val acronym = trimmed.substring(0, eq).trim()
            if (acronym.isEmpty()) continue
            when (trimmed.substring(eq + 1).trim().uppercase()) {
                "SHOW" -> out[acronym] = Override.SHOW
                "HIDE" -> out[acronym] = Override.HIDE
                else -> out.remove(acronym)
            }
        }
        return out
    }

    fun serialize(overrides: Map<String, Override>): String =
        overrides.filterValues { it != Override.AUTO }
            .entries.joinToString(",") {
                "${it.key}=${if (it.value == Override.SHOW) "SHOW" else "HIDE"}"
            }

    fun read(app: OsmandApplication?): Map<String, Override> = try {
        parse(app?.settings?.getCustomRenderProperty(MARINER_OBJECTS_PROPERTY, "")?.get() ?: "")
    } catch (_: Exception) {
        emptyMap()
    }

    fun write(app: OsmandApplication?, overrides: Map<String, Override>) {
        val application = app ?: return
        try {
            application.settings.getCustomRenderProperty(MARINER_OBJECTS_PROPERTY, "")
                .set(serialize(overrides))
        } catch (_: Exception) {
        }
    }
}
