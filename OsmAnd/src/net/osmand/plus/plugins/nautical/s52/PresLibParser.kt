package net.osmand.plus.plugins.nautical.s52

/**
 * Parser for the IHO S-52 Presentation Library digital annex (.dai) record
 * format (EB5-11 full PLIB port, Phase 1). Pure Kotlin, no Android
 * dependencies, so it stays JVM-testable if the test tree ever opens.
 *
 * Record format (verified byte-by-byte against the bundled 4.0.0 file):
 *  - lines end CRLF; each record is "TTTT<spaces><length><content>" where
 *    TTTT is the 4-character record tag and <length> is the decimal content
 *    length; subfields inside a record are separated by 0x1F unit
 *    separators and the final subfield often ends with one;
 *  - directory records ("0001    500001") and terminators ("****    0")
 *    separate the logical record groups and are skipped;
 *  - colours: a COLS record names the scheme (DAY/DUSK/NIGHT); every
 *    following CCIE adds token + CIE x/y/Y for that scheme;
 *  - lookups: a LUPT header (class, geometry, priority, table) + ATTC
 *    attribute conditions + INST drawing commands + DISC display category
 *    (LUCM comment codes are ignored);
 *  - line styles: LNST/LIND/LXPO/LCRF/LVCT; patterns:
 *    PATT/PATD/PXPO/PCRF/PVCT; symbols: SYMB/SYMD/SXPO/SCRF/SVCT.
 *
 * SYMD numeric layout (confirmed against the SVCT geometry of many symbols):
 * name(8) + 'V' + pivotX(5) + pivotY(5) + width(5) + height(5) + minX(5) +
 * minY(5), all fixed-width decimal.
 *
 * E72 (the area-pattern and line-style placement layouts, decoded the same
 * way against every entity's own vector coordinates; the model classes
 * carry the per-field evidence):
 *  - PATD: name(8) + 'V' + type(6) + eight 5-digit fields: the fallback
 *    spacings (fields 1-2), the tile repeat distances (3-4) and the
 *    pattern cell's declared bounding box (5-8). Evidence: DIAMOND1's X
 *    diagonal is exactly one field-3 period wide; every cell's bbox
 *    fields match its PVCT extents.
 *  - LIND: name(8) + six 5-digit fields (a leading '-' tolerated; the two
 *    chart-curve styles carry one): an uninterpreted leading field, the
 *    line anchor Y, the repeat period along the line, the stamp height
 *    and the pivot point. Evidence: every dash style's anchor field
 *    equals its LVCT baseline Y and its period matches or bounds its
 *    drawn X extent (ACHARE51's dash spans exactly one 3030-unit
 *    period). The fields are parsed from the end of the record so the
 *    variable-width class prefix cannot shift them.
 */
object PresLibParser {

    private const val US = '\u001F'

    fun parse(text: String): PresLibData {
        var edition = ""
        val colourTables = LinkedHashMap<String, MutableMap<String, S52CieColour>>()
        val lookups = LinkedHashMap<String, MutableMap<String, MutableList<S52LookupEntry>>>()
        val symbols = LinkedHashMap<String, S52Symbol>()
        val lineStyles = LinkedHashMap<String, S52LineStyle>()
        val patterns = LinkedHashMap<String, S52Pattern>()

        var currentScheme: String? = null

        // Lookup entry accumulation.
        var luTable = ""
        var luClass = ""
        var luGeom = 'A'
        var luPriority = 0
        var luAttrs: Map<String, String> = emptyMap()
        var luInst: List<String> = emptyList()
        var luDisc = ""

        // Symbol accumulation.
        var symName: String? = null
        var symPivotX = 0; var symPivotY = 0
        var symW = 0; var symH = 0; var symMinX = 0; var symMinY = 0
        var symRefs: Map<Char, String> = emptyMap()
        val symCmds = mutableListOf<List<String>>()

        // Line style accumulation.
        var lsName: String? = null
        var lsRefs: Map<Char, String> = emptyMap()
        // E72: the LIND placement fields (see S52LineStyle).
        var lsAnchorY = 0; var lsPeriod = 0; var lsHeight = 0; var lsPivotX = 0; var lsPivotY = 0
        val lsCmds = mutableListOf<List<String>>()

        // Pattern accumulation.
        var patName: String? = null
        var patType = ""
        var patRefs: Map<Char, String> = emptyMap()
        // E72: the PATD tiling fields (see S52Pattern).
        var patSpacing1 = 0; var patSpacing2 = 0; var patTileX = 0; var patTileY = 0
        var patWidth = 0; var patHeight = 0; var patMinX = 0; var patMinY = 0
        val patCmds = mutableListOf<List<String>>()

        fun flushLookup() {
            if (luTable.isNotEmpty()) {
                val byClass = lookups.getOrPut(luTable) { LinkedHashMap() }
                val list = byClass.getOrPut(luClass) { mutableListOf() }
                list.add(S52LookupEntry(luClass, luGeom, luPriority, luTable, luAttrs, luInst, luDisc))
            }
            luTable = ""
        }

        fun flushSymbol() {
            val n = symName
            if (n != null && symCmds.isNotEmpty()) {
                symbols[n] = S52Symbol(n, symPivotX, symPivotY, symW, symH, symMinX, symMinY, symRefs, ArrayList(symCmds))
            }
            symName = null
            symCmds.clear()
        }

        fun flushLineStyle() {
            val n = lsName
            if (n != null && lsCmds.isNotEmpty()) {
                lineStyles[n] = S52LineStyle(n, lsRefs, ArrayList(lsCmds), lsAnchorY, lsPeriod, lsHeight, lsPivotX, lsPivotY)
            }
            lsName = null
            lsCmds.clear()
        }

        fun flushPattern() {
            val n = patName
            if (n != null && patCmds.isNotEmpty()) {
                patterns[n] = S52Pattern(n, patType, patRefs, ArrayList(patCmds), patSpacing1, patSpacing2, patTileX, patTileY, patWidth, patHeight, patMinX, patMinY)
            }
            patName = null
            patCmds.clear()
        }

        for (rawLine in text.split("\r\n")) {
            if (rawLine.length < 5) continue
            when (rawLine.substring(0, 4)) {
                "LBID" -> edition = content(rawLine)
                "COLS" -> {
                    val c = content(rawLine)
                    currentScheme = if (c.length > 10) c.substring(10) else null
                    if (currentScheme != null) {
                        colourTables.getOrPut(currentScheme!!) { LinkedHashMap() }
                    }
                }
                "CCIE" -> {
                    val scheme = currentScheme ?: continue
                    val c = content(rawLine)
                    if (c.length <= 5) continue
                    val token = c.substring(0, 5)
                    val parts = c.substring(5).split(US)
                    if (parts.size >= 3) {
                        val x = parts[0].trim().toDoubleOrNull()
                        val y = parts[1].trim().toDoubleOrNull()
                        val lum = parts[2].trim().toDoubleOrNull()
                        if (x != null && y != null && lum != null) {
                            colourTables[scheme]?.put(token, S52CieColour(x, y, lum))
                        }
                    }
                }
                "LUPT" -> {
                    flushLookup()
                    val c = content(rawLine)
                    if (c.length >= 24) {
                        luClass = c.substring(10, 16)
                        luGeom = c[16]
                        luPriority = c.substring(17, 22).toIntOrNull() ?: 0
                        luTable = c.substring(23)
                        luAttrs = emptyMap()
                        luInst = emptyList()
                        luDisc = ""
                    } else {
                        luTable = ""
                    }
                }
                "ATTC" -> {
                    val c = content(rawLine)
                    luAttrs = parseAttributeConditions(c)
                }
                "INST" -> {
                    luInst = content(rawLine).split(';').filter { it.isNotEmpty() }
                }
                "DISC" -> {
                    luDisc = content(rawLine)
                }
                "SYMB" -> {
                    flushSymbol()
                }
                "SYMD" -> {
                    val c = content(rawLine)
                    if (c.length >= 39) {
                        symName = c.substring(0, 8)
                        symPivotX = c.substring(9, 14).toIntOrNull() ?: 0
                        symPivotY = c.substring(14, 19).toIntOrNull() ?: 0
                        symW = c.substring(19, 24).toIntOrNull() ?: 0
                        symH = c.substring(24, 29).toIntOrNull() ?: 0
                        symMinX = c.substring(29, 34).toIntOrNull() ?: 0
                        symMinY = c.substring(34, 39).toIntOrNull() ?: 0
                    }
                }
                "SCRF" -> {
                    symRefs = parseColourRefs(content(rawLine))
                }
                "SVCT" -> {
                    val cmds = content(rawLine).split(';').filter { it.isNotEmpty() }
                    if (cmds.isNotEmpty()) symCmds.add(cmds)
                }
                "LNST" -> {
                    flushLineStyle()
                }
                "LIND" -> {
                    val c = content(rawLine)
                    if (c.length >= 8) {
                        lsName = c.substring(0, 8)
                        // E72: the six 5-digit placement fields close the
                        // record (all 55 styles carry exactly 30 trailing
                        // chars; the chart-curve styles carry one negative
                        // field). Parsed from the end so a leading anomaly
                        // cannot shift the alignment.
                        val rest = c.substring(8)
                        lsAnchorY = trailingInt(rest, 5)
                        lsPeriod = trailingInt(rest, 4)
                        lsHeight = trailingInt(rest, 3)
                        lsPivotX = trailingInt(rest, 2)
                        lsPivotY = trailingInt(rest, 1)
                    }
                }
                "LCRF" -> {
                    lsRefs = parseColourRefs(content(rawLine))
                }
                "LVCT" -> {
                    val cmds = content(rawLine).split(';').filter { it.isNotEmpty() }
                    if (cmds.isNotEmpty()) lsCmds.add(cmds)
                }
                "PATT" -> {
                    flushPattern()
                }
                "PATD" -> {
                    val c = content(rawLine)
                    if (c.length >= 15) {
                        patName = c.substring(0, 8)
                        patType = c.substring(9, 15)
                        // E72: the trailing eight 5-digit tiling fields
                        // (every PATD record of the bundled file carries
                        // exactly 40).
                        if (c.length >= 55) {
                            patSpacing1 = c.substring(15, 20).toIntOrNull() ?: 0
                            patSpacing2 = c.substring(20, 25).toIntOrNull() ?: 0
                            patTileX = c.substring(25, 30).toIntOrNull() ?: 0
                            patTileY = c.substring(30, 35).toIntOrNull() ?: 0
                            patWidth = c.substring(35, 40).toIntOrNull() ?: 0
                            patHeight = c.substring(40, 45).toIntOrNull() ?: 0
                            patMinX = c.substring(45, 50).toIntOrNull() ?: 0
                            patMinY = c.substring(50, 55).toIntOrNull() ?: 0
                        }
                    }
                }
                "PCRF" -> {
                    patRefs = parseColourRefs(content(rawLine))
                }
                "PVCT" -> {
                    val cmds = content(rawLine).split(';').filter { it.isNotEmpty() }
                    if (cmds.isNotEmpty()) patCmds.add(cmds)
                }
                else -> {
                    // Directory records, terminators and the descriptive
                    // fields (LUCM, SXPO, LXPO, PXPO) are intentionally
                    // skipped.
                }
            }
        }
        flushLookup()
        flushSymbol()
        flushLineStyle()
        flushPattern()

        val frozenColourTables = LinkedHashMap<String, Map<String, S52CieColour>>()
        for ((k, v) in colourTables) frozenColourTables[k] = java.util.Collections.unmodifiableMap(v)
        return PresLibData(edition, frozenColourTables, lookups, symbols, lineStyles, patterns)
    }

    /**
     * E72: the n-th 5-digit field counted from the END of [s] (1 = the
     * last), tolerating a leading '-' (the CHRVID02/CHRVDEL2 chart-curve
     * styles carry one); 0 when the slice is not a 5-char integer.
     */
    private fun trailingInt(s: String, nFromEnd: Int): Int {
        var end = s.length
        repeat(nFromEnd - 1) {
            end -= 5
            if (end < 0) return 0
        }
        val start = end - 5
        if (start < 0) return 0
        return s.substring(start, end).toIntOrNull() ?: 0
    }

    /** "TTTT<spaces><len><content>" -> "<content>" without a trailing 0x1F. */
    private fun content(line: String): String {
        var i = 4
        while (i < line.length && line[i] == ' ') i++
        while (i < line.length && line[i] in '0'..'9') i++
        var end = line.length
        if (end > 0 && line[end - 1] == US) end--
        return line.substring(i, end)
    }

    /**
     * ATTC conditions: 0x1F-separated fields, each "LABEL(6)" + expected
     * value (empty or "?" = the attribute must be present, value unconstrained).
     */
    private fun parseAttributeConditions(c: String): Map<String, String> {
        val parts = c.split(US).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (p in parts) {
            if (p.length <= 6) {
                out[p] = ""
            } else {
                out[p.substring(0, 6)] = p.substring(6)
            }
        }
        return out
    }

    /** SCRF/LCRF/PCRF: 6-char groups, letter(1) + colour token(5). */
    private fun parseColourRefs(c: String): Map<Char, String> {
        val out = LinkedHashMap<Char, String>()
        var i = 0
        while (i + 6 <= c.length) {
            out[c[i]] = c.substring(i + 1, i + 6)
            i += 6
        }
        return out
    }
}
