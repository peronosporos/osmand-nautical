package net.osmand.plus.plugins.nautical.s57.style

/**
 * Standardized S-52 color tokens and their mappings for Day and Night modes.
 */
enum class NauticalColor(val dayHex: Int, val nightHex: Int) {
    DEEP_WATER(0xFFFFFFFF.toInt(), 0xEE120000.toInt()), // White / Pitch dark red-black (#EE120000)
    SAFETY_ZONE(0xFFBFDFFF.toInt(), 0x308B0000.toInt()), // Medium Blue / Translucent dark crimson (#308B0000)
    SHALLOW_WATER(0xFFA6E1FF.toInt(), 0x308B0000.toInt()), // Light Blue / Translucent dark crimson (#308B0000)
    SAFETY_CONTOUR(0xFF000000.toInt(), 0xFFFF1744.toInt()), // Black / Bold Monochromatic Red (#FFFF1744)
    LAND_AREA(0xFFFFE3A3.toInt(), 0xFF330005.toInt()), // Tan / Dark Red-Brown
    BUOY_PORT(0xFFFF0000.toInt(), 0xFFFF1744.toInt()), // Red / Monochromatic Red (#FFFF1744)
    BUOY_STARBOARD(0xFF00FF00.toInt(), 0xFFFF5252.toInt()), // Green / Vibrant Red (#FFFF5252)
    DANGER(0xFFFF00FF.toInt(), 0xFFFF1744.toInt()); // Magenta / Vibrant Red (#FFFF1744)

    fun getColor(isNight: Boolean): Int = if (isNight) nightHex else dayHex
}

/**
 * Defines how a feature should be rendered on the map.
 */
data class S57StyleRule(
    val strokeWidth: Float = 1f,
    val strokeColor: NauticalColor? = null,
    val fillColor: NauticalColor? = null,
    val dashEffect: FloatArray? = null,
    val symbolId: SymbolId? = null,
    val priority: Int = 0,
    /**
     * EB5-11 full PLIB port (Phase 1): the S-52 Presentation Library symbol
     * name resolved by the lookup (e.g. BOYLAT13). When present and
     * renderable, the map layer draws it from the bundled .dai vector data;
     * otherwise the legacy fields below apply.
     */
    val s52SymbolName: String? = null,
    /**
     * EB5-11 Phase 4: a supplementary PLIB symbol stamped at the same
     * position as [s52SymbolName] (each symbol's own pivot carries its
     * designed offset), from the conditional symbology procedures - e.g.
     * the QUAPOS01 position-approximate marker or the RESTRN01
     * entry-restriction stamp. Drawn whenever renderable; never suppresses
     * the primary presentation.
     */
    val s52SecondarySymbolName: String? = null,
    /**
     * EB5-11 Phase 5: true when the PLIB display-category filter places
     * this feature outside the mariner's selected category, so the layer
     * skips drawing it entirely. Only set when the Presentation Library
     * lookup resolved an entry for the class (unknown classes never hide;
     * the safety contour bypasses the filter per the base-display rule).
     */
    val hidden: Boolean = false,
    /**
     * E72: the S-52 area fill colour token resolved by the PLIB lookup or
     * the conditional symbology procedures (the AC() instruction). When
     * the token resolves in the bundled colour tables the layer fills the
     * area with it; the legacy [fillColor] applies otherwise. The AC()
     * transparency argument is not interpreted (fills render opaque;
     * Part I not in hand).
     */
    val s52FillColourToken: String? = null,
    /**
     * E72: the S-52 area pattern name (the AP() instruction) tiled over
     * the area when the pattern exists in the bundled library.
     */
    val s52PatternName: String? = null,
    /**
     * E72: the S-52 boundary line-style name (the LC() instruction)
     * stamped along the area boundary; the legacy [strokeColor] stroke
     * applies when the style does not resolve.
     */
    val s52BoundaryStyleName: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is S57StyleRule) return false
        return strokeWidth == other.strokeWidth &&
                strokeColor == other.strokeColor &&
                fillColor == other.fillColor &&
                dashEffect.contentEquals(other.dashEffect) &&
                symbolId == other.symbolId &&
                priority == other.priority &&
                s52SymbolName == other.s52SymbolName &&
                s52SecondarySymbolName == other.s52SecondarySymbolName &&
                s52FillColourToken == other.s52FillColourToken &&
                s52PatternName == other.s52PatternName &&
                s52BoundaryStyleName == other.s52BoundaryStyleName &&
                hidden == other.hidden
    }

    override fun hashCode(): Int {
        var result = strokeWidth.hashCode()
        result = 31 * result + (strokeColor?.hashCode() ?: 0)
        result = 31 * result + (fillColor?.hashCode() ?: 0)
        result = 31 * result + (dashEffect?.contentHashCode() ?: 0)
        result = 31 * result + (symbolId?.hashCode() ?: 0)
        result = 31 * result + priority
        result = 31 * result + (s52SymbolName?.hashCode() ?: 0)
        result = 31 * result + (s52SecondarySymbolName?.hashCode() ?: 0)
        result = 31 * result + (s52FillColourToken?.hashCode() ?: 0)
        result = 31 * result + (s52PatternName?.hashCode() ?: 0)
        result = 31 * result + (s52BoundaryStyleName?.hashCode() ?: 0)
        result = 31 * result + if (hidden) 1 else 0
        return result
    }
}

/**
 * Identifiers for nautical symbols (Simplified).
 */
enum class SymbolId {
    LATERAL_PORT,
    LATERAL_STARBOARD,
    ISOLATED_DANGER,
    SAFE_WATER,
    SPECIAL_PURPOSE,
    LIGHT_MAJOR,
    LIGHT_MINOR,
    ROCK_AWASH,
    WRECK,
    OBSTRUCTION,
    HAZARD_CLUSTER,
    CARDINAL_NORTH,
    CARDINAL_EAST,
    CARDINAL_SOUTH,
    CARDINAL_WEST,
    BUOY_PORT,
    BUOY_STARBOARD,
    BUOY_NORTH,
    BUOY_EAST,
    BUOY_SOUTH,
    BUOY_WEST,
    BEACON_PORT,
    BCN_STARBOARD
}
