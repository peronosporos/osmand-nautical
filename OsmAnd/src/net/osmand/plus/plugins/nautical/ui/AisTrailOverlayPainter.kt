package net.osmand.plus.plugins.nautical.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import net.osmand.data.RotatedTileBox
import net.osmand.plus.plugins.nautical.NauticalPlugin

/**
 * Draws the breadcrumb trails (tracks) of AIS targets whose track toggle is
 * enabled. Extracted verbatim from NauticalAisLayer in the U41 god-class
 * split round; the layer now delegates here.
 */
class AisTrailOverlayPainter(private val plugin: NauticalPlugin) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.rgb(0, 180, 216)
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val trackPath = Path()

    fun draw(canvas: Canvas, tileBox: RotatedTileBox) {
        val manager = plugin.aisManager ?: return
        val aisObjects = manager.getAisObjects()
        val isNight = NauticalPlugin.isNightVision(plugin.application)
        trackPaint.color = if (isNight) 0x80FF1744.toInt() else Color.rgb(0, 180, 216)

        for (ais in aisObjects) {
            if (manager.isTrackEnabled(ais.mmsi)) {
                val breadcrumbs = manager.getBreadcrumbs(ais.mmsi)
                if (breadcrumbs.size >= 2) {
                    trackPath.reset()
                    var first = true
                    for ((lat, lon) in breadcrumbs) {
                        val x = tileBox.getPixXFromLatLon(lat, lon)
                        val y = tileBox.getPixYFromLatLon(lat, lon)
                        if (first) {
                            trackPath.moveTo(x, y)
                            first = false
                        } else {
                            trackPath.lineTo(x, y)
                        }
                    }
                    canvas.drawPath(trackPath, trackPaint)
                }
            }
        }
    }
}
