package net.osmand.plus.plugins.nautical.s52

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * Executes S-52 Presentation Library vector commands (EB5-11 full PLIB
 * port, Phase 1). The command set below is a complete census of every
 * SVCT/LVCT/PVCT record of the bundled 4.0.0 file:
 *
 *  SPx    set pen colour (x = the entity's SCRF/LCRF/PCRF colour letter)
 *  SWn    set stroke width n
 *  STn    transparency flag (ignored: the Android paints are opaque and the
 *         NIGHT palette already carries the dimming in its CIE values)
 *  PMn    pen mode flag (ignored: every occurrence in the file carries 0)
 *  PUx,y  move the pen without drawing
 *  PDx,y  draw a line to x,y and leave the pen there
 *  FP     fill the polygon described by the PD sequence since the last fill
 *  CIr    circle of radius r at the current pen position
 *  SCs,n  stamp the embedded symbol s at the current pen position (n is a
 *         PLIB weight field; every occurrence in the file carries 2, treated
 *         as 1:1 with an honest note)
 *
 * The symbol space is the PLIB's own coordinate system (Y grows up); the
 * renderer flips Y for the canvas and anchors the symbol's pivot point to
 * the feature position.
 *
 * E72: the interpreter is shared by the symbol, pattern and line-style
 * surfaces (drawSymbol, drawPatternTiled, drawLineStyleStamps); the
 * pattern tiling honours the PATD repeat fields (staggered rows for
 * STGCON) and the line-style stamping honours the LIND anchor/period/
 * pivot fields, both decoded against the bundled file's own vector
 * geometry (see PresLibParser / PresLibData).
 */

object S52VectorRenderer {

    private const val MAX_EMBED_DEPTH = 2

    /**
     * Draws one symbol anchored at (x, y). [colourOf] resolves the entity's
     * colour letters to ARGB (already scheme-resolved by the caller).
     */
    fun drawSymbol(
        canvas: Canvas,
        symbol: S52Symbol,
        x: Float,
        y: Float,
        pxPerUnit: Float,
        colourOf: (Char) -> Int,
        strokePaint: Paint,
        fillPaint: Paint,
        resolveSymbol: (String) -> S52Symbol?,
        depth: Int = 0
    ) {
        executeCommands(
            canvas, symbol.commandLists,
            { ux -> x + (ux - symbol.pivotX) * pxPerUnit },
            { uy -> y - (uy - symbol.pivotY) * pxPerUnit },
            colourOf, pxPerUnit, strokePaint, fillPaint, resolveSymbol, depth
        )
    }

    /**
     * E72: the shared command interpreter (the Phase 1 census set).
     * [sx]/[sy] map PLIB style units (Y grows up) to the canvas; the caller
     * supplies the anchor, so the same execution serves symbols, pattern
     * tiles and line-style stamps. Behaviour is identical to the Phase 1
     * drawSymbol, including the immediate per-segment PD draw (SP colour
     * changes apply per segment) and the FP polygon collected since the
     * last PU.
     */
    private fun executeCommands(
        canvas: Canvas,
        cmdLists: List<List<String>>,
        sx: (Int) -> Float,
        sy: (Int) -> Float,
        colourOf: (Char) -> Int,
        pxPerUnit: Float,
        strokePaint: Paint,
        fillPaint: Paint,
        resolveSymbol: (String) -> S52Symbol?,
        depth: Int
    ) {
        var penX = 0
        var penY = 0
        var hasPen = false
        var polygon = mutableListOf<Pair<Int, Int>>()

        for (cmds in cmdLists) {
            for (cmd in cmds) {
                when {
                    cmd.length == 3 && cmd.startsWith("SP") -> {
                        val c = colourOf(cmd[2])
                        strokePaint.color = c
                        fillPaint.color = c
                    }
                    cmd.startsWith("SW") -> {
                        val w = cmd.substring(2).toFloatOrNull() ?: 1f
                        // The PLIB widths are hairlines in symbol units; on
                        // a handheld screen 1 maps to a visible ~1px baseline
                        // scaled with the render scale (tunable constant).
                        strokePaint.strokeWidth = maxOf(1f, w * pxPerUnit * 50f)
                    }
                    cmd.startsWith("ST") || cmd.startsWith("PM") -> {
                        // Ignored by design; see the class KDoc.
                    }
                    cmd.startsWith("PU") -> {
                        val p = coords(cmd.substring(2))
                        if (p != null) {
                            penX = p.first
                            penY = p.second
                            hasPen = true
                            polygon = mutableListOf()
                        }
                    }
                    cmd.startsWith("PD") -> {
                        val p = coords(cmd.substring(2))
                        if (p != null) {
                            // Drawn immediately: SP colour changes must apply
                            // per segment, so no batched path is used here.
                            if (hasPen) {
                                canvas.drawLine(sx(penX), sy(penY), sx(p.first), sy(p.second), strokePaint)
                            }
                            penX = p.first
                            penY = p.second
                            hasPen = true
                            polygon.add(Pair(p.first, p.second))
                        }
                    }
                    cmd == "FP" -> {
                        if (polygon.size >= 3) {
                            val fillPath = Path()
                            fillPath.moveTo(sx(polygon[0].first), sy(polygon[0].second))
                            for (i in 1 until polygon.size) {
                                fillPath.lineTo(sx(polygon[i].first), sy(polygon[i].second))
                            }
                            fillPath.close()
                            canvas.drawPath(fillPath, fillPaint)
                        }
                        polygon = mutableListOf()
                    }
                    cmd.startsWith("CI") -> {
                        val r = cmd.substring(2).toFloatOrNull()
                        if (r != null && hasPen) {
                            canvas.drawCircle(sx(penX), sy(penY), r * pxPerUnit, strokePaint)
                        }
                    }
                    cmd.startsWith("SC") -> {
                        val rest = cmd.substring(2)
                        val name = rest.substringBefore(',')
                        val embedded = resolveSymbol(name)
                        if (embedded != null && depth < MAX_EMBED_DEPTH && hasPen) {
                            val ax = sx(penX)
                            val ay = sy(penY)
                            executeCommands(
                                canvas, embedded.commandLists,
                                { ux -> ax + (ux - embedded.pivotX) * pxPerUnit },
                                { uy -> ay - (uy - embedded.pivotY) * pxPerUnit },
                                colourOf, pxPerUnit, strokePaint, fillPaint, resolveSymbol, depth + 1
                            )
                        }
                    }
                    else -> {
                        // Unknown commands are skipped rather than guessed.
                    }
                }
            }
        }
    }

    /**
     * E72: tiles one area pattern over [bounds], clipped to [clip] when
     * non-null. The grid starts outside the bounds' top-left corner so
     * tiles straddling the edges render; STGCON patterns stagger alternate
     * rows by half the horizontal step. The per-pattern step resolution
     * (the PATD repeat fields with the documented fallback) and the Y-axis
     * flip are documented at S52Pattern / patternStepX.
     */
    fun drawPatternTiled(
        canvas: Canvas,
        pattern: S52Pattern,
        clip: Path?,
        bounds: RectF,
        pxPerUnit: Float,
        colourOf: (Char) -> Int,
        strokePaint: Paint,
        fillPaint: Paint,
        resolveSymbol: (String) -> S52Symbol?
    ) {
        val stepX = patternStepX(pattern) * pxPerUnit
        val stepY = patternStepY(pattern) * pxPerUnit
        // A sub-4px tile cannot render legibly at this zoom; the pattern
        // is skipped (the fill/boundary presentations stand alone).
        if (stepX < 4f || stepY < 4f) return
        val staggered = pattern.patternType == "STGCON"
        canvas.save()
        if (clip != null) canvas.clipPath(clip)
        var row = 0
        var top = bounds.top - stepY
        while (top < bounds.bottom) {
            var left = bounds.left - stepX + (if (staggered && row % 2 == 1) stepX * 0.5f else 0f)
            while (left < bounds.right) {
                executeCommands(
                    canvas, pattern.commandLists,
                    { ux -> left + (ux - pattern.minX) * pxPerUnit },
                    { uy -> top + (pattern.minY + pattern.height - uy) * pxPerUnit },
                    colourOf, pxPerUnit, strokePaint, fillPaint, resolveSymbol, 0
                )
                left += stepX
            }
            top += stepY
            row++
        }
        canvas.restore()
    }

    /**
     * E72: stamps one line style repeatedly along the boundary polyline
     * [points] (screen coordinates, in draw order). Every
     * [S52LineStyle.period] pixels the stamp is anchored at the path point
     * with the style's pivot, rotated to the local travel direction; the
     * PLIB Y-up convention places style content above the anchor to the
     * left of travel. The final stamp may overrun the line end (the PLIB
     * defines no clipping). False when the repeat is too small to render
     * legibly, so the caller falls back to a plain stroke.
     */
    fun drawLineStyleStamps(
        canvas: Canvas,
        style: S52LineStyle,
        points: List<Pair<Float, Float>>,
        pxPerUnit: Float,
        colourOf: (Char) -> Int,
        strokePaint: Paint,
        fillPaint: Paint,
        resolveSymbol: (String) -> S52Symbol?
    ): Boolean {
        if (points.size < 2) return false
        val periodPx = style.period * pxPerUnit
        if (periodPx < 3f) return false
        val cum = FloatArray(points.size)
        for (i in 1 until points.size) {
            val dx = points[i].first - points[i - 1].first
            val dy = points[i].second - points[i - 1].second
            cum[i] = cum[i - 1] + Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        }
        val total = cum[points.size - 1]
        var stampD = 0f
        var seg = 1
        while (stampD <= total) {
            while (seg < points.size - 1 && cum[seg] < stampD) seg++
            val segStart = cum[seg - 1]
            val segLen = cum[seg] - segStart
            val t = if (segLen > 0f) ((stampD - segStart) / segLen).coerceIn(0f, 1f) else 0f
            val ax = points[seg - 1].first + (points[seg].first - points[seg - 1].first) * t
            val ay = points[seg - 1].second + (points[seg].second - points[seg - 1].second) * t
            val angleDeg = Math.toDegrees(
                Math.atan2(
                    (points[seg].second - points[seg - 1].second).toDouble(),
                    (points[seg].first - points[seg - 1].first).toDouble()
                )
            ).toFloat()
            canvas.save()
            canvas.rotate(angleDeg, ax, ay)
            executeCommands(
                canvas, style.commandLists,
                { ux -> ax + (ux - style.pivotX) * pxPerUnit },
                { uy -> ay - (uy - style.anchorY) * pxPerUnit },
                colourOf, pxPerUnit, strokePaint, fillPaint, resolveSymbol, 0
            )
            canvas.restore()
            stampD += periodPx
        }
        return true
    }

    /**
     * E72: the horizontal tile step - the PATD field-3 repeat distance,
     * unless it is implausibly smaller than a quarter of the cell (only
     * SNDWAV01's 29-unit field in the bundled data), in which case the
     * field-1 fallback spacing wins when it clears the cell, else the cell
     * itself (geometry-derived approximation; the Part II format text is
     * not in hand).
     */
    private fun patternStepX(p: S52Pattern): Int {
        if (p.width <= 0) return p.tileSpacingX
        if (p.tileSpacingX * 4 >= p.width) return p.tileSpacingX
        return if (p.spacing1 > p.width) p.spacing1 else p.width
    }

    /**
     * E72: the vertical tile step, mirroring [patternStepX] with the
     * PATD field-4 / field-2 pair.
     */
    private fun patternStepY(p: S52Pattern): Int {
        if (p.height <= 0) return p.tileSpacingY
        if (p.tileSpacingY * 4 >= p.height) return p.tileSpacingY
        return if (p.spacing2 in 1..9999 && p.spacing2 > p.height) p.spacing2 else p.height
    }

    private fun coords(s: String): Pair<Int, Int>? {
        val comma = s.indexOf(',')
        if (comma <= 0) return null
        val x = s.substring(0, comma).trim().toIntOrNull() ?: return null
        val y = s.substring(comma + 1).trim().toIntOrNull() ?: return null
        return Pair(x, y)
    }
}
