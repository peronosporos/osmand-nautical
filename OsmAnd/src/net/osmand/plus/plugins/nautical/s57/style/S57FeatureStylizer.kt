package net.osmand.plus.plugins.nautical.s57.style

import net.osmand.plus.plugins.nautical.s57.S57Object
import net.osmand.plus.plugins.nautical.s57.S57PrimitiveType
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Translates S-57 objects into visual style rules based on attributes and safety parameters.
 */
object S57FeatureStylizer {

    enum class DepthUnit(val factor: Double, val suffix: String) {
        METERS(1.0, "m"),
        FEET(3.28084, "ft"),
        FATHOMS(0.546807, "fm");

        companion object {
            fun fromIndex(index: Int): DepthUnit {
                return when (index) {
                    1 -> FEET
                    2 -> FATHOMS
                    else -> METERS
                }
            }
        }
    }

    fun convertDepth(depthMeters: Double, unit: DepthUnit): Double {
        return depthMeters * unit.factor
    }

    fun formatSounding(depthMeters: Double, unit: DepthUnit, tideOffsetMeters: Double = 0.0): Pair<String, String> {
        // A negative effective value is a drying height: an S-57 sounding
        // above the vertical datum, optionally submerged by the tide offset.
        // It is not clamped to zero: INT 1 and the S-52 presentation library
        // draw the magnitude underlined instead (the renderer drops the
        // minus sign and underlines the value). floor keeps the fraction in
        // 0..9 for negative values too (toInt would truncate toward zero and
        // flip the first fraction digit of a drying height).
        val effectiveDepth = depthMeters + tideOffsetMeters
        val converted = convertDepth(effectiveDepth, unit)
        val intVal = floor(converted).toInt()
        val fracDigit = ((converted - intVal) * 10.0).roundToInt().coerceIn(0, 9).toString()
        return Pair(intVal.toString(), fracDigit)
    }

    fun getStyleForFeature(
        feature: S57Object,
        safetyContour: Double,
        shallowContour: Double,
        context: android.content.Context? = null,
        s52DisplayCategory: String = "OTHER",
        s52PointMode: String = "SIMPLIFIED",
        marinerOverrides: Map<String, net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides.Override> = emptyMap()
    ): S57StyleRule {
        val rule = when (feature.acronym) {
            "DEPCNT" -> styleDepthContour(feature, safetyContour)
            "DEPARE" -> styleDepthArea(feature, safetyContour, shallowContour)
            "LNDARE" -> S57StyleRule(fillColor = NauticalColor.LAND_AREA, priority = 10)
            "BOYLAT" -> styleBuoyLateral(feature)
            "BCNLAT" -> styleBuoyLateral(feature)
            "BOYCAR" -> styleBuoyCardinal(feature)
            "BCNCAR" -> styleBuoyCardinal(feature)
            "BOYSAW" -> S57StyleRule(symbolId = SymbolId.SAFE_WATER, priority = 80)
            "BCNSAW" -> S57StyleRule(symbolId = SymbolId.SAFE_WATER, priority = 80)
            "BOYISD" -> S57StyleRule(symbolId = SymbolId.ISOLATED_DANGER, priority = 80)
            "LIGHTS" -> styleLight(feature)
            "OBSTRN" -> styleObstruction(feature)
            "UWTROC" -> S57StyleRule(symbolId = SymbolId.ROCK_AWASH, priority = 50)
            "WRECKS" -> S57StyleRule(symbolId = SymbolId.WRECK, priority = 60)
            "BOYSPP" -> S57StyleRule(symbolId = SymbolId.SPECIAL_PURPOSE, priority = 80)
            "BCNSPP" -> S57StyleRule(symbolId = SymbolId.SPECIAL_PURPOSE, priority = 80)
            "SOUNDG" -> styleSounding(feature, safetyContour)
            else -> S57StyleRule(strokeColor = NauticalColor.DEEP_WATER)
        }
        // EB5-11 full PLIB port (Phase 4): resolve the Presentation Library
        // lookup for the feature's geometry, run the conditional symbology
        // procedures the entry delegates to, and carry the resulting PLIB
        // symbol names so the layer draws them from the bundled .dai vector
        // data. The legacy rule above stays the fallback for everything the
        // lookup or the procedures do not resolve.
        return applyS52Presentation(rule, feature, safetyContour, shallowContour, context, s52DisplayCategory, s52PointMode, marinerOverrides)
    }

    /**
     * EB5-11 Phase 5: the mariners' display-category setting, read through
     * the custom-render-property channel (the precedented channel - the
     * plugin has no settings UI of its own for these; the user sets them
     * via OsmAnd's custom rendering properties). Values: BASE, STANDARD,
     * OTHER (the default never hides anything).
     */
    const val S52_DISPLAY_CATEGORY_PROPERTY = "nauticalS52DisplayCategory"

    /**
     * EB5-11 Phase 5: the mariners' point-symbol mode setting (the S-52
     * SIMPLIFIED vs PAPER_CHART symbol modes). Values: SIMPLIFIED (the
     * default, matching the plugin's simplified hand symbols) or
     * PAPER_CHART (chart-like point symbols, which also activates the
     * TOPMAR01 topmark procedure).
     */
    const val S52_POINT_MODE_PROPERTY = "nauticalS52PointMode"

    /**
     * EB5-11 Phase 4: the PLIB presentation pass. Point features resolve
     * against the mariner's selected point-symbol table (SIMPLIFIED, the
     * ECDIS simplified-point mode, or PAPER_CHART from the Phase 5 mariners'
     * mode setting), line features against the LINES table and area
     * features against PLAIN_BOUNDARIES. Entries delegating to CS(...)
     * procedures go through the S52Csp dispatcher; the entry's own non-CS
     * instructions remain the base presentation, and the supplementary
     * procedures (RESTRN01, QUAPOS01, SYMINS02) append to it. The any-class
     * '######' QUESMRK fallback is honoured for points (the S-52
     * unknown-object presentation) but suppressed for the area centroid
     * stamp, because meta classes like coverage areas would otherwise stamp
     * question marks over whole polygons.
     *
     * E62: the mariner's per-object-class overrides are consulted
     * before the category filter - a forced HIDE hides the class under
     * every display-category selection (even when the PLIB pass itself
     * is skipped), a forced SHOW bypasses the category filter, AUTO
     * leaves the Phase 5 rules untouched (the overrides come from the
     * ENC manager's mariner-objects sheet through the custom-render-
     * property channel).
     *
     * EB5-11 Phase 5: the display-category filter runs after the lookup -
     * an entry whose DISC category falls outside the mariner's selection
     * hides its feature entirely (the layer skips hidden styles). The
     * safety contour bypasses the filter (S-52 keeps it on the base display
     * even though the DEPCNT lookup entry itself carries OTHER), and
     * classes the lookup cannot resolve never hide (no data, no filtering).
     */
    private fun applyS52Presentation(
        rule: S57StyleRule,
        feature: S57Object,
        safetyContour: Double,
        shallowContour: Double,
        context: android.content.Context?,
        s52DisplayCategory: String,
        s52PointMode: String,
        marinerOverrides: Map<String, net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides.Override> = emptyMap()
    ): S57StyleRule {
        // E62: the forced HIDE needs neither the presentation library
        // nor the category filter, so it applies before both.
        if (marinerOverrides[feature.acronym] ==
            net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides.Override.HIDE
        ) {
            return rule.copy(hidden = true)
        }
        if (context == null) return rule
        val data = net.osmand.plus.plugins.nautical.s52.PresLib.get(context) ?: return rule
        val geometry = when (feature.primitiveType) {
            S57PrimitiveType.POINT -> 'P'
            S57PrimitiveType.LINE -> 'L'
            S57PrimitiveType.AREA -> 'A'
            else -> return rule
        }
        val table = when (geometry) {
            'P' -> if (s52PointMode == "PAPER_CHART") "PAPER_CHART" else "SIMPLIFIED"
            'L' -> "LINES"
            else -> "PLAIN_BOUNDARIES"
        }
        val entry = net.osmand.plus.plugins.nautical.s52.S52Lookup.findEntry(
            data, table, feature.acronym, feature.attributes, allowAnyClassFallback = geometry != 'A'
        ) ?: return rule
        // Phase 5: the display-category filter. The safety contour is the
        // documented exception (it stays on the base display). A forced
        // SHOW override (E62) bypasses the filter entirely.
        if (marinerOverrides[feature.acronym] !=
            net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides.Override.SHOW &&
            !net.osmand.plus.plugins.nautical.s52.S52Lookup.isCategoryVisible(entry.displayCategory, s52DisplayCategory)
        ) {
            val isSafetyContour = feature.acronym == "DEPCNT" &&
                    feature.attributes["VALDCO"]?.toDoubleOrNull() == safetyContour
            if (!isSafetyContour) return rule.copy(hidden = true)
        }
        val ctx = net.osmand.plus.plugins.nautical.s52.S52CspContext(
            feature.acronym, geometry, feature.attributes,
            safetyContour, shallowContour,
            net.osmand.plus.plugins.nautical.s52.S52Csp.DEFAULT_DEEP_CONTOUR
        )
        val symbols = net.osmand.plus.plugins.nautical.s52.S52Csp.effectiveSymbols(entry, ctx, data)
        var result = rule
        if (symbols.first != null || symbols.second != null) {
            result = if (feature.acronym == "SOUNDG") {
                // SOUNDG keeps the layer's sounding-text presentation (the
                // SOUNDG03 port); a procedure-resolved glyph (swept /
                // low-accuracy) rides along as the secondary stamp.
                result.copy(s52SecondarySymbolName = symbols.second ?: symbols.first)
            } else {
                result.copy(s52SymbolName = symbols.first, s52SecondarySymbolName = symbols.second)
            }
        }
        if (geometry == 'L' &&
            net.osmand.plus.plugins.nautical.s52.S52Csp.conditionalProcedure(entry) == "QUAPOS01" &&
            net.osmand.plus.plugins.nautical.s52.S52Csp.quaposUnreliable(feature.attributes)
        ) {
            // QUAPOS01 for lines: the inaccurate-position dashed presentation.
            result = result.copy(dashEffect = floatArrayOf(10f, 6f))
        }
        if (geometry == 'A') {
            // E72: the area presentation - the AC()/AP()/LC() instructions
            // of the effective instruction list (the CSP dispatcher's
            // outputs included, e.g. the OBSTRN07/WRECKS05 AP(FOULAR01)
            // foul pattern for dangerous areas) carry the PLIB area fill
            // colour, pattern and boundary line style. Extracted once
            // here; the layer resolves them against the bundled library
            // with the legacy rule as the fallback.
            val eff = net.osmand.plus.plugins.nautical.s52.S52Csp.effectiveInstructions(entry, ctx, data)
            val fill = firstInstructionArg(eff, "AC(")
            val pattern = firstInstructionArg(eff, "AP(")
            val boundary = firstInstructionArg(eff, "LC(")
            if (fill != null || pattern != null || boundary != null) {
                result = result.copy(
                    s52FillColourToken = fill,
                    s52PatternName = pattern,
                    s52BoundaryStyleName = boundary
                )
            }
        }
        return result
    }

    /**
     * E72: the first argument of the first "<prefix>ARG" instruction of
     * [instructions] (AC/AP/LC), truncated at a comma (the AC()
     * transparency argument is not interpreted); null when the list
     * carries none.
     */
    private fun firstInstructionArg(instructions: List<String>, prefix: String): String? {
        for (cmd in instructions) {
            if (cmd.startsWith(prefix) && cmd.endsWith(")")) {
                val body = cmd.substring(prefix.length, cmd.length - 1)
                return body.substringBefore(',').ifEmpty { null }
            }
        }
        return null
    }

    private fun styleDepthContour(feature: S57Object, safetyContour: Double): S57StyleRule {
        val valdc = feature.attributes["VALDCO"]?.toDoubleOrNull()
        return if (valdc != null && valdc <= safetyContour) {
            S57StyleRule(strokeWidth = 2.5f, strokeColor = NauticalColor.SAFETY_CONTOUR, priority = 40)
        } else {
            S57StyleRule(strokeWidth = 1f, strokeColor = NauticalColor.DEEP_WATER, priority = 30)
        }
    }

    private fun styleDepthArea(feature: S57Object, safetyContour: Double, shallowContour: Double): S57StyleRule {
        val drval1 = feature.attributes["DRVAL1"]?.toDoubleOrNull() ?: 0.0
        return when {
            drval1 < shallowContour -> S57StyleRule(fillColor = NauticalColor.SHALLOW_WATER, priority = 5)
            drval1 < safetyContour -> S57StyleRule(fillColor = NauticalColor.SAFETY_ZONE, priority = 3)
            else -> S57StyleRule(fillColor = NauticalColor.DEEP_WATER, priority = 0)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun styleSounding(feature: S57Object, safetyContour: Double): S57StyleRule {
        // Sounding value is usually in SG3D or attributes. 
        // For stylizer, we just define the rule.
        return S57StyleRule(priority = 150) 
    }

    private fun styleBuoyLateral(feature: S57Object): S57StyleRule {
        // COLOUR: 3 = red, 4 = green. MARSYS: 1 = IALA A, 2 = IALA B.
        // IALA A (default plugin region): port-hand marks are red, starboard
        // green. IALA B (e.g. US charts) swaps the two colour meanings.
        val colour = feature.attributes["COLOUR"]?.split(",")?.firstOrNull()
        val isIalaB = feature.attributes["MARSYS"]?.trim() == "2"
        val acronym = feature.acronym
        val symbol = if (acronym == "BOYLAT") {
            when (colour) {
                "3" -> if (isIalaB) SymbolId.BUOY_STARBOARD else SymbolId.BUOY_PORT
                "4" -> if (isIalaB) SymbolId.BUOY_PORT else SymbolId.BUOY_STARBOARD
                else -> SymbolId.SPECIAL_PURPOSE
            }
        } else {
            when (colour) {
                "3" -> if (isIalaB) SymbolId.BCN_STARBOARD else SymbolId.BEACON_PORT
                "4" -> if (isIalaB) SymbolId.BEACON_PORT else SymbolId.BCN_STARBOARD
                else -> SymbolId.SPECIAL_PURPOSE
            }
        }
        return S57StyleRule(symbolId = symbol, priority = 80)
    }

    private fun styleBuoyCardinal(feature: S57Object): S57StyleRule {
        val category = feature.attributes["CATCAM"] // 1: North, 2: East, 3: South, 4: West
        val acronym = feature.acronym
        val symbol = if (acronym == "BOYCAR") {
            when (category) {
                "1" -> SymbolId.BUOY_NORTH
                "2" -> SymbolId.BUOY_EAST
                "3" -> SymbolId.BUOY_SOUTH
                "4" -> SymbolId.BUOY_WEST
                else -> SymbolId.SPECIAL_PURPOSE
            }
        } else {
            when (category) {
                "1" -> SymbolId.CARDINAL_NORTH
                "2" -> SymbolId.CARDINAL_EAST
                "3" -> SymbolId.CARDINAL_SOUTH
                "4" -> SymbolId.CARDINAL_WEST
                else -> SymbolId.SPECIAL_PURPOSE
            }
        }
        return S57StyleRule(symbolId = symbol, priority = 80)
    }

    private fun styleLight(feature: S57Object): S57StyleRule {
        val strokeColor = when (feature.attributes["COLOUR"]?.split(",")?.firstOrNull()) {
            "3" -> NauticalColor.BUOY_PORT
            "4" -> NauticalColor.BUOY_STARBOARD
            "11" -> NauticalColor.DANGER // Orange
            else -> NauticalColor.DEEP_WATER // White
        }
        val symbol = if ((feature.attributes["HEIGHT"]?.toDoubleOrNull() ?: 0.0) > 10.0) {
            SymbolId.LIGHT_MAJOR
        } else {
            SymbolId.LIGHT_MINOR
        }
        return S57StyleRule(symbolId = symbol, strokeColor = strokeColor, priority = 100)
    }

    private fun styleObstruction(feature: S57Object): S57StyleRule {
        // WATLEV (S-57): 1 = partly submerged at high water, 2 = always dry,
        // 3 = always under water/submerged, 4 = covers and uncovers,
        // 5 = awash. An OBSTRN is never a wreck: do not fabricate WRECK
        // symbology; differentiate by hazard priority only.
        // Paint order (EB5-10): the map layer sorts features by ascending
        // priority, so a HIGHER value paints LATER, on top of the others.
        // Rank the dangers accordingly: submerged (3) is the most dangerous
        // (hidden) and paints on top; awash (5) next; dry (2) the least,
        // beneath the others. Covers-and-uncovers/unknown (4/else) stay
        // between. Cross-class order (UWTROC 50, WRECKS 60, buoys 80) is
        // untouched: obstructions keep painting above wrecks.
        return when (feature.attributes["WATLEV"]?.trim()) {
            "3" -> S57StyleRule(symbolId = SymbolId.OBSTRUCTION, priority = 75)
            "5" -> S57StyleRule(symbolId = SymbolId.OBSTRUCTION, priority = 70)
            "2" -> S57StyleRule(symbolId = SymbolId.OBSTRUCTION, priority = 60)
            else -> S57StyleRule(symbolId = SymbolId.OBSTRUCTION, priority = 65)
        }
    }
}
