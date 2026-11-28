package net.osmand.plus.plugins.nautical.ui

/**
 * Flag-country lookup from the first three digits of an MMSI (the
 * Maritime Identification Digits). The assignments below follow the
 * ITU MID table as summarized by Wikipedia
 * (Maritime identification digits); previously the dialog's inline
 * table mis-assigned 238 (Croatia) to Greece, 212 (Cyprus) to Germany,
 * and 243 (Hungary) to Morocco, and treated unassigned 202-204, 213-217,
 * and 231 as Albania/Germany/Finland. Unlisted MIDs resolve to null and
 * the UI honestly shows no flag.
 */
object AisMidCountries {

    @JvmStatic
    fun countryForMmsi(mmsi: Int): String? {
        val mid = mmsi.toString().take(3).toIntOrNull() ?: return null
        return countryForMid(mid)
    }

    @JvmStatic
    fun countryForMid(mid: Int): String? = when (mid) {
        201 -> "Albania"
        202 -> "Andorra"
        203 -> "Austria"
        205 -> "Belgium"
        209, 210, 212 -> "Cyprus"
        211, 218 -> "Germany"
        219, 220 -> "Denmark"
        224, 225 -> "Spain"
        226, 227, 228 -> "France"
        230 -> "Finland"
        in 232..235 -> "United Kingdom"
        236 -> "Gibraltar"
        237, 239, 240, 241 -> "Greece"
        238 -> "Croatia"
        242 -> "Morocco"
        243 -> "Hungary"
        in 244..246 -> "Netherlands"
        247 -> "Italy"
        in 257..259 -> "Norway"
        261 -> "Poland"
        263 -> "Portugal"
        265, 266 -> "Sweden"
        271 -> "Turkey"
        316 -> "Canada"
        338, in 366..369 -> "United States"
        503 -> "Australia"
        512 -> "New Zealand"
        else -> null
    }
}
