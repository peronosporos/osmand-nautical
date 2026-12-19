package net.osmand.plus.plugins.nautical.s52

/**
 * S-52 colour tokens -> sRGB (EB5-11 full PLIB port, Phase 1).
 *
 * The .dai defines every token as a CIE 1931 chromaticity (x, y, luminance Y
 * in percent) per scheme; the conversion is the standard CIE XYZ -> linear
 * sRGB matrix (D65) followed by the sRGB transfer curve.
 *
 * Scheme honesty: the bundled .dai carries DAY / DUSK / NIGHT (the paper
 * spec's DAY_BRIGHT / DAY_WHITEBACK / DAY_BLACKBACK variants collapse into
 * the single DAY table in the digital annex).
 */
object S52Colours {

    /** Scheme selection for the current display mode. */
    fun schemeName(isNight: Boolean, isDusk: Boolean = false): String = when {
        isNight -> "NIGHT"
        isDusk -> "DUSK"
        else -> "DAY"
    }

    /** CIE 1931 (x, y, Y%) -> sRGB 8888 with the D65 standard observer. */
    fun cieToArgb(colour: S52CieColour): Int {
        if (colour.y <= 0.0) return 0xFF000000.toInt()
        val factor = colour.luminance / colour.y
        val bigX = colour.x * factor
        val bigY = colour.luminance
        val bigZ = (1.0 - colour.x - colour.y) * factor
        val rLinear = 3.2406 * bigX - 1.5372 * bigY - 0.4986 * bigZ
        val gLinear = -0.9689 * bigX + 1.8758 * bigY + 0.0415 * bigZ
        val bLinear = 0.0557 * bigX - 0.2040 * bigY + 1.0570 * bigZ
        val r = gamma(clamp01(rLinear))
        val g = gamma(clamp01(gLinear))
        val b = gamma(clamp01(bLinear))
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    /** Token -> ARGB for the scheme; null when the token is not in the table. */
    fun colourOf(data: PresLibData, scheme: String, token: String): Int? {
        val cie = data.colourTables[scheme]?.get(token) ?: return null
        return cieToArgb(cie)
    }

    private fun clamp01(v: Double): Double = if (v < 0.0) 0.0 else if (v > 1.0) 1.0 else v

    private fun gamma(linear: Double): Int {
        val v = if (linear <= 0.0031308) linear * 12.92 else 1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055
        return (clamp01(v) * 255.0 + 0.5).toInt()
    }
}
