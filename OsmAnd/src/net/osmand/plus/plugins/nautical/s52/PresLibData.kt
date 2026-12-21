package net.osmand.plus.plugins.nautical.s52

/**
 * S-52 Presentation Library data model (EB5-11 full PLIB port, Phase 1).
 *
 * Parsed from the IHO PresLib_e4.0.0.dai digital annex (the official "IHO
 * ECDIS Presentation Library for ECDIS Ed 4 revision 0" data file, bundled
 * verbatim as the res/raw/preslib_e4_0_0.dai resource; byte-exact, git blob
 * sha a2c0dac1). Edition honesty: 4.0.0 data plus the corrections documented
 * in the S-52 PresLib Ed 4.0.3 Part I Addendum; a newer .dai can be swapped
 * in without structural change (the parser reads the LBID edition string).
 */

/** One lookup-table entry (a LUPT/ATTC/INST/DISC record group of the .dai). */
class S52LookupEntry(
    /** S-57 object class acronym (6 chars; '######' = the any-class fallback entry). */
    val className: String,
    /** Geometry primitive: A = area, L = line, P = point. */
    val geometry: Char,
    /** S-52 display priority (higher paints later, on top). */
    val displayPriority: Int,
    /** Lookup table name: PLAIN_BOUNDARIES, SYMBOLIZED_BOUNDARIES, LINES, PAPER_CHART, SIMPLIFIED. */
    val tableName: String,
    /** Attribute conditions (label -> expected value; empty value = present with any value). */
    val attributeConditions: Map<String, String>,
    /** The INST record's drawing commands, e.g. SY(QUESMRK1);LS(DASH,1,CHMGD). */
    val instructions: List<String>,
    /** S-52 display category: DISPLAYBASE, STANDARD, OTHER, MARINERS STANDARD, MARINERS OTHER. */
    val displayCategory: String
) {
    /** The first SY(name) instruction's symbol name, or null. */
    fun symbolName(): String? {
        for (cmd in instructions) {
            if (cmd.length > 4 && cmd.startsWith("SY(") && cmd.endsWith(")")) {
                return cmd.substring(3, cmd.length - 1)
            }
        }
        return null
    }

    /** True when the entry delegates to a conditional symbology procedure: CS(NAME). */
    fun hasConditionalSymbology(): Boolean {
        for (cmd in instructions) {
            if (cmd.startsWith("CS(")) return true
        }
        return false
    }
}

/** A vector symbol (SYMB group). Geometry lives in the PLIB symbol space (Y grows up). */
class S52Symbol(
    val name: String,
    /** Pivot point: the symbol-space point anchored to the feature position. */
    val pivotX: Int,
    val pivotY: Int,
    val width: Int,
    val height: Int,
    val minX: Int,
    val minY: Int,
    /** Colour letter -> S-52 colour token (e.g. 'A' -> CHMGD), from the SCRF record. */
    val colourRefs: Map<Char, String>,
    /** The SVCT vector command lists, in file order. */
    val commandLists: List<List<String>>
)

/**
 * A line-style stamp (LNST group): vector commands stamped repeatedly along
 * the boundary it decorates.
 *
 * E72: the LIND record's trailing six 5-digit fields carry the stamp's
 * placement geometry, decoded against every style's own LVCT coordinates
 * (each dash style's anchor equals its LVCT baseline Y and its period
 * matches or bounds its drawn X extent; see PresLibParser): the anchor Y
 * is the style-space height the boundary line runs at, the period the
 * repeat distance along the line, and the pivot the point anchored onto
 * the line. The first LIND field (values 0..5305, once negative) has no
 * geometry-anchored reading and is not interpreted (the Part II format
 * text is not in hand).
 */
class S52LineStyle(
    val name: String,
    val colourRefs: Map<Char, String>,
    val commandLists: List<List<String>>,
    /** The style-space Y the boundary line runs at (LIND field 2). */
    val anchorY: Int = 0,
    /** The repeat distance along the line in style units (LIND field 3). */
    val period: Int = 0,
    /** The stamp's declared bounding-box height (LIND field 4). */
    val height: Int = 0,
    /** The stamp's pivot X, anchored to the line point (LIND field 5). */
    val pivotX: Int = 0,
    /** The stamp's pivot Y (LIND field 6). */
    val pivotY: Int = 0
)

/**
 * An area pattern stamp (PATT group): vector commands tiled over the area.
 *
 * E72: the PATD record's trailing eight 5-digit fields carry the tiling
 * geometry, decoded against every pattern's own PVCT coordinates (the
 * DIAMOND1 X diagonal is exactly one field-3 period wide; every cell's
 * declared bbox matches its PVCT extents; see PresLibParser): fields 3/4
 * are the tile repeat distances and fields 5-8 the pattern cell's
 * declared bounding box, which includes embedded SC() symbols that a
 * PVCT point scan alone would miss. Fields 1/2 carry the fallback
 * spacing used when a declared tile field is implausibly small against
 * the cell (only SNDWAV01's 29-unit field in the bundled data).
 */
class S52Pattern(
    val name: String,
    /** Pattern type string from PATD (STGCON = staggered rows, LINCON = linear grid). */
    val patternType: String,
    val colourRefs: Map<Char, String>,
    val commandLists: List<List<String>>,
    /** PATD field 1: the fallback horizontal repeat distance. */
    val spacing1: Int = 0,
    /** PATD field 2: the fallback vertical repeat distance. */
    val spacing2: Int = 0,
    /** The tile repeat distance along X (PATD field 3). */
    val tileSpacingX: Int = 0,
    /** The tile repeat distance along Y (PATD field 4). */
    val tileSpacingY: Int = 0,
    /** The pattern cell's declared width (PATD field 5). */
    val width: Int = 0,
    /** The pattern cell's declared height (PATD field 6). */
    val height: Int = 0,
    /** The pattern cell's declared min X (PATD field 7). */
    val minX: Int = 0,
    /** The pattern cell's declared min Y (PATD field 8). */
    val minY: Int = 0
)

/** A CIE 1931 chromaticity definition of one S-52 colour token in one scheme. */
class S52CieColour(
    val x: Double,
    val y: Double,
    /** Luminance Y in percent (0..100). */
    val luminance: Double
)

/** The complete parsed Presentation Library. */
class PresLibData(
    /** The LBID provenance string (edition + production date). */
    val edition: String,
    /** Colour scheme name (DAY/DUSK/NIGHT) -> colour token -> CIE colour. */
    val colourTables: Map<String, Map<String, S52CieColour>>,
    /** Lookup table name -> class acronym -> entries in file order. */
    val lookups: Map<String, Map<String, List<S52LookupEntry>>>,
    val symbols: Map<String, S52Symbol>,
    val lineStyles: Map<String, S52LineStyle>,
    val patterns: Map<String, S52Pattern>
)
