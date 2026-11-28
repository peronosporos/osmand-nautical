package net.osmand.plus.plugins.nautical.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import net.osmand.data.RotatedTileBox
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.shared.aistracker.AisObjType

/**
 * Draws the special AIS symbols: SART rescue-strobe markers and AtoN
 * diamonds. Extracted verbatim from NauticalAisLayer in the U41 god-class
 * split round; the layer now delegates here.
 */
class AisSpecialSymbolsOverlayPainter(private val plugin: NauticalPlugin) {

    private val sartCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFFFF1744.toInt()
    }
    private val sartFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x40FF1744.toInt()
    }
    private val sartCrosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = 0xFFFF1744.toInt()
    }

    private val strobeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFFFF1744.toInt()
    }
    private val strobeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x40FF1744.toInt()
    }
    private val strobeRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFF1744.toInt()
    }

    private val atonDiamondPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xDDFFB300.toInt()
    }
    private val atonStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.WHITE
    }
    private val atonCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.BLACK
    }
    private val atonDiamondPath = Path()

    private fun isOwnObjectHidden(ais: net.osmand.shared.aistracker.AisObject): Boolean {
        val ownMmsi = plugin.aisOwnMmsi.get()
        return (ownMmsi != 0) && (ais.mmsi == ownMmsi) && (!plugin.aisDisplayOwnPosition.get())
    }

    fun draw(canvas: Canvas, tileBox: RotatedTileBox) {
        val manager = plugin.aisManager ?: return
        val aisObjects = manager.getAisObjects()
        if (aisObjects.isEmpty()) return

        val isNight = NauticalPlugin.isNightVision(plugin.application)
        val density = plugin.application.resources.displayMetrics.density
        val now = System.currentTimeMillis()
        val pulseFactor = (kotlin.math.sin((now % 1000L) / 1000.0 * Math.PI * 2.0) * 0.5 + 0.5).toFloat()

        sartCirclePaint.color = 0xFFFF1744.toInt()
        sartFillPaint.color = if (isNight) 0x30FF1744.toInt() else 0x40FF1744.toInt()
        sartCrosshairPaint.color = if (isNight) 0xFFFF8A80.toInt() else 0xFFFF1744.toInt()
        atonStrokePaint.color = if (isNight) 0xFFFF8A80.toInt() else Color.WHITE
        atonCrossPaint.color = if (isNight) 0xEE120000.toInt() else Color.BLACK

        for (ais in aisObjects) {
            if (isOwnObjectHidden(ais)) continue
            val pos = ais.position ?: continue

            val isSart = (ais.objectClass == AisObjType.AIS_SART) || (ais.mmsi in 970000000..974999999)
            val isAton = (ais.objectClass == AisObjType.AIS_ATON) || (ais.objectClass == AisObjType.AIS_ATON_VIRTUAL)

            if (!isSart && !isAton) continue

            val x = tileBox.getPixXFromLatLon(pos.latitude, pos.longitude)
            val y = tileBox.getPixYFromLatLon(pos.latitude, pos.longitude)

            if (isSart) {
                val radius = (14f + 6f * pulseFactor) * density
                strobeRingPaint.color = 0xFFFF1744.toInt()
                strobeFillPaint.color = if (isNight) 0x40FF1744.toInt() else 0x50FF1744.toInt()
                strobeRayPaint.color = if (isNight) 0xFFFF8A80.toInt() else 0xFFFF1744.toInt()

                canvas.drawCircle(x, y, radius, strobeFillPaint)
                canvas.drawCircle(x, y, radius, strobeRingPaint)
                canvas.drawCircle(x, y, radius * 0.5f, strobeRingPaint)

                // 8 radial strobe rays extending outward
                val rayLen = 28f * density
                for (angleDeg in 0 until 360 step 45) {
                    val rad = Math.toRadians(angleDeg.toDouble())
                    val rx1 = x + (radius * kotlin.math.sin(rad)).toFloat()
                    val ry1 = y - (radius * kotlin.math.cos(rad)).toFloat()
                    val rx2 = x + (rayLen * kotlin.math.sin(rad)).toFloat()
                    val ry2 = y - (rayLen * kotlin.math.cos(rad)).toFloat()
                    canvas.drawLine(rx1, ry1, rx2, ry2, strobeRayPaint)
                }

                canvas.drawLine(x - radius * 1.35f, y, x + radius * 1.35f, y, sartCrosshairPaint)
                canvas.drawLine(x, y - radius * 1.35f, x, y + radius * 1.35f, sartCrosshairPaint)
            } else if (isAton) {
                val size = 9f * density
                atonDiamondPath.reset()
                atonDiamondPath.moveTo(x, y - size)
                atonDiamondPath.lineTo(x + size, y)
                atonDiamondPath.lineTo(x, y + size)
                atonDiamondPath.lineTo(x - size, y)
                atonDiamondPath.close()

                atonDiamondPaint.color = if (isNight) {
                    0xDDFF1744.toInt()
                } else if (ais.objectClass == AisObjType.AIS_ATON_VIRTUAL) {
                    0xDD00E5FF.toInt()
                } else {
                    0xDDFFB300.toInt()
                }

                canvas.drawPath(atonDiamondPath, atonDiamondPaint)
                canvas.drawPath(atonDiamondPath, atonStrokePaint)
                canvas.drawLine(x - size * 0.6f, y, x + size * 0.6f, y, atonCrossPaint)
                canvas.drawLine(x, y - size * 0.6f, x, y + size * 0.6f, atonCrossPaint)
            }
        }
    }
}
