package net.osmand.plus.plugins.nautical.ui

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import net.osmand.data.RotatedTileBox
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.shared.util.KMapUtils
import java.util.Locale

/**
 * Draws the parallel-index reference lines (PI corridors) with their anchor
 * circles and labels. Extracted verbatim from NauticalAisLayer in the U41
 * god-class split round; the layer keeps its ParallelIndexLine data class
 * and public piLine1/piLine2 forwarding properties so external callers are
 * unchanged.
 */
class AisParallelIndexOverlayPainter(private val plugin: NauticalPlugin) {

    var piLine1: NauticalAisLayer.ParallelIndexLine? = null
    var piLine2: NauticalAisLayer.ParallelIndexLine? = null

    private val piLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        pathEffect = DashPathEffect(floatArrayOf(14f, 8f), 0f)
        color = 0xFF00E5FF.toInt()
    }
    private val piAnchorLinkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
        color = 0x8000E5FF.toInt()
    }
    private val piAnchorCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0xFF00E5FF.toInt()
    }
    private val piTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = 0xFF00E5FF.toInt()
    }

    fun draw(canvas: Canvas, tileBox: RotatedTileBox) {
        val isNight = NauticalPlugin.isNightVision(plugin.application)
        val density = plugin.application.resources.displayMetrics.density

        val piColor = if (isNight) 0xFFFF1744.toInt() else 0xFF00E5FF.toInt()
        val linkColor = if (isNight) 0x80FF1744.toInt() else 0x8000E5FF.toInt()
        val textColor = if (isNight) 0xFFFF8A80.toInt() else 0xFF00E5FF.toInt()

        piLinePaint.color = piColor
        piAnchorLinkPaint.color = linkColor
        piAnchorCirclePaint.color = piColor
        piTextPaint.color = textColor
        piTextPaint.textSize = 11f * density

        val lines = listOfNotNull(piLine1, piLine2)
        for (pi in lines) {
            if (pi.anchorLat == 0.0 || pi.anchorLon == 0.0) continue

            val offsetAngle = if (pi.isStarboard) (pi.bearingDeg + 90.0) % 360.0 else (pi.bearingDeg - 90.0 + 360.0) % 360.0
            val offsetP = KMapUtils.rhumbDestinationPoint(pi.anchorLat, pi.anchorLon, pi.rangeMeters, offsetAngle)

            val corridorLenM = 15000.0 // 15 km reference length
            val pStart = KMapUtils.rhumbDestinationPoint(offsetP.latitude, offsetP.longitude, corridorLenM, (pi.bearingDeg + 180.0) % 360.0)
            val pEnd = KMapUtils.rhumbDestinationPoint(offsetP.latitude, offsetP.longitude, corridorLenM, pi.bearingDeg)

            val ax = tileBox.getPixXFromLatLon(pi.anchorLat, pi.anchorLon)
            val ay = tileBox.getPixYFromLatLon(pi.anchorLat, pi.anchorLon)
            val ox = tileBox.getPixXFromLatLon(offsetP.latitude, offsetP.longitude)
            val oy = tileBox.getPixYFromLatLon(offsetP.latitude, offsetP.longitude)
            val sx = tileBox.getPixXFromLatLon(pStart.latitude, pStart.longitude)
            val sy = tileBox.getPixYFromLatLon(pStart.latitude, pStart.longitude)
            val ex = tileBox.getPixXFromLatLon(pEnd.latitude, pEnd.longitude)
            val ey = tileBox.getPixYFromLatLon(pEnd.latitude, pEnd.longitude)

            // Anchor point circle & link to corridor
            canvas.drawCircle(ax, ay, 5f * density, piAnchorCirclePaint)
            canvas.drawLine(ax, ay, ox, oy, piAnchorLinkPaint)

            // Parallel Index Corridor line
            canvas.drawLine(sx, sy, ex, ey, piLinePaint)

            // Label
            val rangeNm = pi.rangeMeters / 1852.0
            val sideStr = if (pi.isStarboard) "STBD" else "PORT"
            val labelText = String.format(Locale.US, "%s: %.0f°T / %.2fNM %s", pi.label, pi.bearingDeg, rangeNm, sideStr)
            canvas.drawText(labelText, ox + 8f * density, oy - 6f * density, piTextPaint)
        }
    }
}
