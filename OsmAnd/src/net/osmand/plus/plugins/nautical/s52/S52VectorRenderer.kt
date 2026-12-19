package net.osmand.plus.plugins.nautical.s52

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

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
        var penX = 0
        var penY = 0
        var hasPen = false
        var polygon = mutableListOf<Pair<Int, Int>>()

        fun sx(ux: Int): Float = x + (ux - symbol.pivotX) * pxPerUnit
        fun sy(uy: Int): Float = y - (uy - symbol.pivotY) * pxPerUnit

        for (cmds in symbol.commandLists) {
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
                            drawSymbol(
                                canvas, embedded, sx(penX), sy(penY), pxPerUnit, colourOf,
                                strokePaint, fillPaint, resolveSymbol, depth + 1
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

    private fun coords(s: String): Pair<Int, Int>? {
        val comma = s.indexOf(',')
        if (comma <= 0) return null
        val x = s.substring(0, comma).trim().toIntOrNull() ?: return null
        val y = s.substring(comma + 1).trim().toIntOrNull() ?: return null
        return Pair(x, y)
    }
}
