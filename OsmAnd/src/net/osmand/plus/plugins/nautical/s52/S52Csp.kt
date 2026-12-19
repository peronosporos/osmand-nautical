package net.osmand.plus.plugins.nautical.s52

/**
 * The S-52 conditional symbology procedures (EB5-11 full PLIB port, Phase 4).
 *
 * The Presentation Library's lookup tables delegate 12 procedures via the
 * CS(name) instruction (census against the bundled 4.0.0 .dai: RESTRN01 x62,
 * OBSTRN07 x7, SLCONS04 x5, SYMINS02 x5, DEPARE03 x4, WRECKS05 x4, QUAPOS01
 * x4, RESARE04 x2, LIGHTS06 x2, SOUNDG03 x2, DEPCNT03 x1, TOPMAR01 x1).
 * This object dispatches and implements them, returning drawing
 * instructions in the same SY()/LS()/LC()/AP()/AC() command vocabulary the
 * tables use, so the results are testable without a canvas.
 *
 * EDITION HONESTY: the S-52 PresLib Part I procedural descriptions are NOT
 * in hand (only the .dai data, the 4.0.3 Part I Addendum symbol catalogue
 * and the 4.0.2 arborescence are). Every procedure below is therefore an
 * approximation reconstructed from (a) the .dai's own data - the SXPO symbol
 * descriptions and the LOWACC/ACHRES/FSHRES/ENTRES line-style names pin down
 * the intended outputs, (b) the S-52 Ed 6.1.1 concepts, and (c) the
 * plugin's existing presentation logic. Per-procedure caveats are recorded
 * in each KDoc; the S-52 Part I text should refine them later.
 *
 * Pure Kotlin, no Android dependencies, JVM-testable like the parser.
 */

/** The inputs a conditional symbology procedure is allowed to consult. */
class S52CspContext(
    /** S-57 object class acronym (e.g. OBSTRN); some procedures branch on it. */
    val className: String,
    /** Geometry primitive the lookup entry was resolved for: A, L or P. */
    val geometry: Char,
    /** The feature's S-57 attributes (label -> value; values may be comma lists). */
    val attributes: Map<String, String>?,
    /** The safety contour / safety depth in metres (the plugin's single setting doubles as both). */
    val safetyContour: Double,
    /** The shallow contour in metres. */
    val shallowContour: Double,
    /** The deep contour in metres (S52Csp.DEFAULT_DEEP_CONTOUR until a dedicated setting exists). */
    val deepContour: Double
)

object S52Csp {

    /**
     * Deep contour default. S-52 leaves the deep contour to the mariner;
     * the plugin has no dedicated setting yet, so the dispatcher uses this
     * tunable default (do not present it as an IHO-mandated value).
     */
    const val DEFAULT_DEEP_CONTOUR = 30.0

    /**
     * The three procedures that SUPPLEMENT the lookup entry's own base
     * instructions instead of replacing them (RESTRN01 adds restriction
     * symbology to the area's base presentation, QUAPOS01 adds the
     * approximate-position presentation, SYMINS02 adds a mariner-installed
     * symbol). The other nine determine the whole presentation.
     */
    private val SUPPLEMENTARY = setOf("RESTRN01", "QUAPOS01", "SYMINS02")

    /** The first CS(name) instruction of the entry, or null. */
    fun conditionalProcedure(entry: S52LookupEntry): String? {
        for (cmd in entry.instructions) {
            if (cmd.startsWith("CS(") && cmd.length > 3) {
                return cmd.substring(3, cmd.length - 1).trim()
            }
        }
        return null
    }

    /** The entry's own instructions with the CS(...) delegation removed. */
    fun baseInstructions(entry: S52LookupEntry): List<String> {
        return entry.instructions.filter { !it.startsWith("CS(") }
    }

    /**
     * Runs the entry's conditional symbology and returns the effective
     * instruction list: the procedure's output appended after the base
     * instructions for the supplementary procedures, replacing them for the
     * symbol-determining ones; the base instructions alone when the
     * procedure makes no decision (returns null) or the entry carries no
     * CS(...) at all.
     */
    fun effectiveInstructions(entry: S52LookupEntry, ctx: S52CspContext, data: PresLibData): List<String> {
        val base = baseInstructions(entry)
        val name = conditionalProcedure(entry) ?: return base
        val output = run(name, ctx, data) ?: return base
        return if (name in SUPPLEMENTARY) base + output else output
    }

    /**
     * The primary and supplementary PLIB symbol names the effective
     * instruction list resolves to (the first and second SY(...) commands).
     * Point features draw the primary at the position and the secondary at
     * the same position (each symbol's own pivot carries its designed
     * offset); area features stamp them at the area centroid.
     */
    fun effectiveSymbols(entry: S52LookupEntry, ctx: S52CspContext, data: PresLibData): Pair<String?, String?> {
        val syms = effectiveInstructions(entry, ctx, data).mapNotNull { symbolOf(it) }
        return Pair(syms.getOrNull(0), syms.getOrNull(1))
    }

    /** "SY(NAME)" or "SY(NAME,PARAM)" -> NAME; null for other commands. */
    internal fun symbolOf(instruction: String): String? {
        if (!instruction.startsWith("SY(")) return null
        val body = instruction.substring(3, instruction.length - 1)
        val cut = body.indexOfFirst { it == ',' }
        return (if (cut >= 0) body.substring(0, cut) else body).trim()
    }

    /** Dispatches one procedure; null = no decision, keep the base. */
    internal fun run(name: String, ctx: S52CspContext, data: PresLibData): List<String>? {
        return when (name) {
            "DEPARE03" -> depare03(ctx)
            "DEPCNT03" -> depcnt03(ctx)
            "OBSTRN07" -> obstrn07(ctx)
            "WRECKS05" -> wrecks05(ctx)
            "LIGHTS06" -> lights06(ctx)
            "SOUNDG03" -> soundg03(ctx)
            "QUAPOS01" -> quapos01(ctx)
            "RESTRN01" -> restrn01(ctx)
            "RESARE04" -> resare04(ctx)
            "SLCONS04" -> slcons04(ctx)
            "SYMINS02" -> symins02(ctx, data)
            "TOPMAR01" -> topmar01(ctx)
            else -> null
        }
    }

    // ------------------------------------------------------------------
    // Depth areas and depth contours
    // ------------------------------------------------------------------

    /**
     * DEPARE03 (area DEPARE/DRGARE): the four-shade depth band selection.
     * The .dai's own DAY colour ladder fixes the band tokens: DEPVS
     * (medium_blue) up to the shallow contour, DEPMS (light_blue) up to the
     * safety contour, DEPMD (pale_blue) up to the deep contour, DEPDW
     * (white) beyond. A DEPARE without depth values takes the no-data
     * presentation the tables spell out for the DRVAL1?/DRVAL2? entries:
     * AC(NODTA) + the PRTSUR01 pattern.
     *
     * CAVEAT: DRVAL1 (the shallowest depth) is used as the band selector;
     * Part I may refine the band edges (e.g. inclusive vs exclusive) and
     * the DRVAL2 role. The layer keeps its existing three-band DEPARE fill
     * for now; this classification is exposed for the PLIB fill switch.
     */
    internal fun depare03(ctx: S52CspContext): List<String>? {
        val drval1 = ctx.attributes?.get("DRVAL1")?.toDoubleOrNull()
            ?: return listOf("AC(NODTA)", "AP(PRTSUR01)")
        return when {
            drval1 < ctx.shallowContour -> listOf("AC(DEPVS)")
            drval1 < ctx.safetyContour -> listOf("AC(DEPMS)")
            drval1 < ctx.deepContour -> listOf("AC(DEPMD)")
            else -> listOf("AC(DEPDW)")
        }
    }

    /**
     * DEPCNT03 (line DEPCNT): depth contour styling by VALDCO against the
     * three contour settings: the safety contour is the bold black line
     * (LS(SOLD,2,CHBLK)), the shallow contour the dashed CSTLN line, the
     * deep contour and any other depth contour thin DEPCN grey, and a
     * DEPCNT without a depth value a dashed grey limit line.
     *
     * CAVEAT: equality is compared against the mariner's settings, not the
     * ECDIS "nearest standard contour at or above the setting" rule, which
     * needs the full contour population and is deferred. The stylizer keeps
     * the plugin's existing safety-contour classification (styleDepthContour),
     * which is the two-band port of this procedure; these instructions are
     * computed for completeness and the future PLIB line-style switch.
     */
    internal fun depcnt03(ctx: S52CspContext): List<String>? {
        val valdc = ctx.attributes?.get("VALDCO")?.toDoubleOrNull()
            ?: return listOf("LS(DASH,1,CHGRD)")
        return when {
            valdc == ctx.safetyContour -> listOf("LS(SOLD,2,CHBLK)")
            valdc == ctx.shallowContour -> listOf("LS(DASH,1,CSTLN)")
            valdc == ctx.deepContour -> listOf("LS(SOLD,1,DEPCN)")
            else -> listOf("LS(SOLD,1,DEPCN)")
        }
    }

    // ------------------------------------------------------------------
    // Dangers: obstructions, rocks, wrecks
    // ------------------------------------------------------------------

    /** True when EXSOU says there is no usable sounding (unknown depth). */
    private fun noSounding(ctx: S52CspContext): Boolean {
        val exsou = ctx.attributes?.get("EXSOU")?.trim()
        return exsou == "2" || (exsou == null && ctx.attributes?.get("VALSOU") == null)
    }

    /** True when VALSOU is known and at or below the safety depth. */
    private fun soundingIsDanger(ctx: S52CspContext): Boolean {
        val valsou = ctx.attributes?.get("VALSOU")?.toDoubleOrNull() ?: return false
        return valsou <= ctx.safetyContour
    }

    /**
     * OBSTRN07 (OBSTRN area/line/point, UWTROC point). The unknown-depth
     * principle from S-52 Ed 6.1.1 applies throughout: an obstruction or
     * rock whose depth is unknown is presented as dangerous.
     *
     * Point selection (from the .dai SXPO descriptions):
     *  - OBSTRN11 "obstruction in the water which is always above water
     *    level" for WATLEV 2 (always dry);
     *  - OBSTRN03 "obstruction which covers and uncovers" for WATLEV 4/5
     *    (covers and uncovers / awash);
     *  - OBSTRN01 "obstruction, depth not stated" (the danger asterisk) for
     *    a dangerous or unknown VALSOU;
     *  - no PLIB symbol (fall back to the legacy presentation) when VALSOU
     *    is known to be deeper than the safety contour and EXSOU does not
     *    report a missing sounding.
     * UWTROC points: UWTROC04 "rock which covers and uncovers or is awash
     * at low water" for WATLEV 4/5, otherwise UWTROC03 "dangerous
     * underwater rock of uncertain depth" (a rock with a known safe VALSOU
     * falls back to the legacy rock presentation).
     *
     * Lines/areas: a dangerous/unknown VALSOU takes the isolated-danger
     * dashed line / the FOULAR01 foul-area pattern; safe ones keep their
     * base presentation.
     *
     * CAVEAT: the EXSOU code reading (2 = no sounding known, 3 = sounding
     * not required) and the WATLEV mapping are from domain knowledge of the
     * S-57 attribute catalogue, not the Part I text; Part I should refine
     * the exact branch order (e.g. CATOBS overrides).
     */
    internal fun obstrn07(ctx: S52CspContext): List<String>? {
        if (ctx.className == "UWTROC" && ctx.geometry == 'P') {
            val watlev = ctx.attributes?.get("WATLEV")?.trim()
            if (watlev == "4" || watlev == "5") return listOf("SY(UWTROC04)")
            if (soundingIsDanger(ctx)) return listOf("SY(UWTROC03)")
            val valsou = ctx.attributes?.get("VALSOU")?.toDoubleOrNull()
            return if (valsou == null) listOf("SY(UWTROC03)") else null
        }
        if (ctx.geometry == 'P') {
            val watlev = ctx.attributes?.get("WATLEV")?.trim()
            if (watlev == "2") return listOf("SY(OBSTRN11)")
            if (watlev == "4" || watlev == "5") return listOf("SY(OBSTRN03)")
            val exsou = ctx.attributes?.get("EXSOU")?.trim()
            if (exsou == "3") return null
            if (soundingIsDanger(ctx) || noSounding(ctx)) return listOf("SY(OBSTRN01)")
            return null
        }
        val danger = soundingIsDanger(ctx) || noSounding(ctx)
        return when (ctx.geometry) {
            'L' -> if (danger) listOf("LS(DASH,1,ISDNG)") else null
            else -> if (danger) listOf("AP(FOULAR01)") else null
        }
    }

    /**
     * WRECKS05 (WRECKS area/line/point). Point selection from the .dai SXPO
     * descriptions:
     *  - WRECKS01 "wreck showing any portion of hull or superstructure at
     *    level of chart datum" when CATWCK reports a visible mast/hull
     *    (4/5) or WATLEV says the wreck shows or dries (1/2/5);
     *  - WRECKS05 "dangerous wreck, depth unknown" for a dangerous or
     *    unknown VALSOU;
     *  - WRECKS04 "non-dangerous wreck, depth unknown" when VALSOU is known
     *    to be deeper than the safety contour.
     * Lines/areas as OBSTRN07 (ISDNG dashed line / FOULAR01 pattern).
     *
     * CAVEAT: CATWCK/WATLEV code readings are domain knowledge; the Part I
     * branch order (CATWCK vs VALSOU precedence) may differ.
     */
    internal fun wrecks05(ctx: S52CspContext): List<String>? {
        val catwck = ctx.attributes?.get("CATWCK")?.split(',')?.map { it.trim() } ?: emptyList()
        val watlev = ctx.attributes?.get("WATLEV")?.trim()
        if (ctx.geometry == 'P') {
            if (catwck.any { it == "4" || it == "5" } || watlev == "1" || watlev == "2" || watlev == "5") {
                return listOf("SY(WRECKS01)")
            }
            if (soundingIsDanger(ctx) || noSounding(ctx)) return listOf("SY(WRECKS05)")
            return listOf("SY(WRECKS04)")
        }
        val danger = soundingIsDanger(ctx) || noSounding(ctx)
        return when (ctx.geometry) {
            'L' -> if (danger) listOf("LS(DASH,1,ISDNG)") else null
            else -> if (danger) listOf("AP(FOULAR01)") else null
        }
    }

    // ------------------------------------------------------------------
    // Lights and soundings
    // ------------------------------------------------------------------

    /**
     * LIGHTS06 (point LIGHTS): the light flare symbol by colour, per the
     * .dai SXPO descriptions: LIGHTS11 red, LIGHTS12 green, LIGHTS13 white
     * or yellow (the default, matching the S-52 default of white). The
     * layer's existing sector-arc rendering (SECTR1/SECTR2) is untouched;
     * the flare replaces the legacy hand-drawn light symbol at the point.
     *
     * CAVEAT: the CATLIT overrides (8 -> strip light LIGHTS81, 12 ->
     * floodlight LIGHTS82) use the S-57 CATLIT code readings from domain
     * knowledge; a multi-colour COLOUR list takes the first listed colour
     * (the plugin's existing light logic does the same). Part I also
     * treats leading/directional lights specially, which is deferred.
     */
    internal fun lights06(ctx: S52CspContext): List<String>? {
        val catlit = ctx.attributes?.get("CATLIT")?.split(',')?.map { it.trim() } ?: emptyList()
        if (catlit.contains("8")) return listOf("SY(LIGHTS81)")
        if (catlit.contains("12")) return listOf("SY(LIGHTS82)")
        val colour = ctx.attributes?.get("COLOUR")?.split(',')?.firstOrNull()?.trim()
        val flare = when (colour) {
            "3" -> "LIGHTS11" // red
            "4" -> "LIGHTS12" // green
            else -> "LIGHTS13" // white / yellow (S-52 default presentation)
        }
        return listOf("SY($flare)")
    }

    /**
     * SOUNDG03 (point SOUNDG): the sounding glyphs decision. The plugin's
     * own sounding-text renderer (integer + subscript fraction, drying
     * underline, tide dot) is the port of the sounding digits; this
     * procedure therefore returns null for an ordinary sounding (the layer
     * keeps the text path) and only resolves the auxiliary glyphs the .dai
     * defines: SOUNDGB1 "symbol for swept sounding" when TECSOU reports
     * the wire-drag survey, and SOUNDGC2 "sounding of low accuracy" when
     * QUAPOS marks the position unreliable.
     *
     * CAVEAT: TECSOU 1 = swept by wire drag is a domain-knowledge reading;
     * the true procedure also honours EXSOU and the mariner's sounding
     * reduction parameter (SNDRM), which the plugin does not model.
     */
    internal fun soundg03(ctx: S52CspContext): List<String>? {
        val tecsou = ctx.attributes?.get("TECSOU")?.split(',')?.map { it.trim() } ?: emptyList()
        if (tecsou.contains("1")) return listOf("SY(SOUNDGB1)")
        if (quaposUnreliable(ctx.attributes)) return listOf("SY(SOUNDGC2)")
        return null
    }

    // ------------------------------------------------------------------
    // Quality of position
    // ------------------------------------------------------------------

    /**
     * QUAPOS01 (LNDARE line/point, COALNE line): the S-52 "inaccurately
     * positioned" presentation. The .dai's own LOWACC line styles pin the
     * outputs: LOWACC21 "coastline or shoreline construction of low
     * accuracy in position" for lines, and the QUAPOS01 symbol ("position
     * approximate", a small dashed marker whose pivot offsets it from the
     * object) as the point supplement.
     *
     * CAVEAT: QUAPOS values 1-3 are read as the ascertained/surveyed
     * qualities and 4 and above as approximate/doubtful/unreliable, from
     * domain knowledge of the S-57 catalogue; an absent QUAPOS is treated
     * as accurate (the producer default). Part I states the exact classes.
     */
    internal fun quapos01(ctx: S52CspContext): List<String>? {
        if (!quaposUnreliable(ctx.attributes)) return null
        return when (ctx.geometry) {
            'P' -> listOf("SY(QUAPOS01)")
            'A' -> listOf("LC(LOWACC31)")
            else -> listOf("LC(LOWACC21)")
        }
    }

    /** True when QUAPOS marks the position approximate/doubtful/unreliable. */
    fun quaposUnreliable(attributes: Map<String, String>?): Boolean {
        val quapos = attributes?.get("QUAPOS")?.trim()?.toIntOrNull() ?: return false
        return quapos >= 4
    }

    // ------------------------------------------------------------------
    // Restrictions and caution areas
    // ------------------------------------------------------------------

    /** The comma-list values of an attribute, trimmed. */
    private fun valuesOf(ctx: S52CspContext, label: String): List<String> {
        return ctx.attributes?.get(label)?.split(',')?.map { it.trim() } ?: emptyList()
    }

    /**
     * RESTRN01 (supplement, 62 area entries): restriction symbology added
     * on top of the area's base presentation. S-57 RESTRN codes read:
     * 1 anchoring restricted, 2 anchoring prohibited, 3 entry restricted,
     * 4 entry prohibited, 5 trawling restricted, 6 trawling prohibited,
     * 7 fishing restricted, 8 fishing prohibited. The .dai's own line
     * styles name the boundary variants (ENTRES51 "boundary of an area
     * where entry is prohibited or restricted", ACHRES51 anchoring,
     * FSHRES51 trawling/fishing), and the ENTRES61 symbol ("area where
     * entry is prohibited or restricted... with other cautions") is the
     * point stamp.
     *
     * CAVEAT: the anchoring/trawling cases only select the boundary style
     * (not consumed by the layer yet); Part I also stamps other caution
     * symbols for the 9+ codes (no-wake etc.), which is deferred.
     */
    internal fun restrn01(ctx: S52CspContext): List<String>? {
        val restrn = valuesOf(ctx, "RESTRN")
        if (restrn.isEmpty()) return null
        return when {
            restrn.any { it == "3" || it == "4" } -> listOf("LC(ENTRES51)", "SY(ENTRES61)")
            restrn.any { it == "1" || it == "2" } -> listOf("LC(ACHRES51)")
            restrn.any { it == "5" || it == "6" || it == "7" || it == "8" } -> listOf("LC(FSHRES51)")
            else -> null
        }
    }

    /**
     * RESARE04 (area RESARE): the restricted-area stamp by RESTRN - the
     * ENTRES61 entry-restriction stamp for the entry codes, and the
     * CTNARE51 caution-area stamp for the other restriction codes. A
     * RESARE without RESTRN keeps only its boundary (no point stamp).
     *
     * CAVEAT: simplified from Part I, which branches on RESTRN and CATRES
     * jointly; the CATRES (nature of restriction) refinement is deferred.
     */
    internal fun resare04(ctx: S52CspContext): List<String>? {
        val restrn = valuesOf(ctx, "RESTRN")
        if (restrn.isEmpty()) return null
        return when {
            restrn.any { it == "3" || it == "4" } -> listOf("SY(ENTRES61)")
            else -> listOf("SY(CTNARE51)")
        }
    }

    // ------------------------------------------------------------------
    // Shoreline constructions, mariner objects, topmarks
    // ------------------------------------------------------------------

    /**
     * SLCONS04 (SLCONS area/line/point). HONEST APPROXIMATION: the full
     * procedure selects mole/dolphin/ramp constructions by CATSLC and the
     * under-construction/dismantled presentation by CONDTN, per Part I
     * which is not in hand. This port makes no override decision (the
     * entry's base instructions stand, e.g. the SIMPLIFIED point base
     * SY(MORFAC03) mooring-dolphin symbol), so the layer presentation is
     * unchanged pending the Part I text.
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun slcons04(ctx: S52CspContext): List<String>? {
        return null
    }

    /**
     * SYMINS02 (supplement, NEWOBJ entries with SYMINS present): draws the
     * mariner-installed symbol named by the SYMINS attribute; an unknown
     * name falls back to the QUESMRK presentation the .dai defines for
     * unsymbolizable objects.
     */
    internal fun symins02(ctx: S52CspContext, data: PresLibData): List<String>? {
        val symins = ctx.attributes?.get("SYMINS")?.trim() ?: return null
        if (symins.isEmpty()) return null
        val known = data.symbols.keys.firstOrNull { it.equals(symins, ignoreCase = true) }
        return if (known != null) listOf("SY($known)") else listOf("SY(QUESMRK1)")
    }

    /**
     * TOPMAR01 (point TOPMAR, PAPER_CHART table only): the topmark symbol
     * by TOPSHD (topmark shape). Buoy-shape symbols are used (the beacon
     * variants TOPMAR22+ differ only in drawing position). Mapped from the
     * .dai SXPO descriptions: cone up/down, the doubled cones (a "1,1" /
     * "2,2" TOPSHD list as drawn on cardinal marks), sphere, board;
     * unmapped shapes take TOPMAR17 "flag or other shape".
     *
     * CAVEAT: the TOPSHD code readings beyond the cones/sphere are from
     * domain knowledge; the doubles mapping covers the "two cones" lists
     * actually present on cardinal data. Not reachable in the SIMPLIFIED
     * mode the stylizer uses; wired for the Phase 5 PAPER_CHART mode.
     */
    internal fun topmar01(ctx: S52CspContext): List<String>? {
        val topshd = valuesOf(ctx, "TOPSHD")
        if (topshd.isEmpty()) return null
        val symbol = when {
            topshd.size >= 2 && topshd.all { it == "1" } -> "TOPMAR05" // 2 cones point up
            topshd.size >= 2 && topshd.all { it == "2" } -> "TOPMAR06" // 2 cones point down
            topshd[0] == "1" -> "TOPMAR02" // cone point up
            topshd[0] == "2" -> "TOPMAR04" // cone point down
            topshd[0] == "3" -> "TOPMAR10" // sphere
            topshd[0] == "4" -> "TOPMAR14" // board
            topshd[0] == "5" -> "TOPMAR65" // x-shape
            else -> "TOPMAR17" // flag or other shape
        }
        return listOf("SY($symbol)")
    }
}
