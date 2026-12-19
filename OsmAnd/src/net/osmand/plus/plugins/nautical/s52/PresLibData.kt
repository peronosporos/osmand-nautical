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

/** A line-style stamp (LNST group): vector commands drawn repeatedly along the line. */
class S52LineStyle(
    val name: String,
    val colourRefs: Map<Char, String>,
    val commandLists: List<List<String>>
)

/** An area pattern stamp (PATT group): vector commands tiled over the area. */
class S52Pattern(
    val name: String,
    /** Pattern type string from PATD (e.g. STGCON = staggered rows). */
    val patternType: String,
    val colourRefs: Map<Char, String>,
    val commandLists: List<List<String>>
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
