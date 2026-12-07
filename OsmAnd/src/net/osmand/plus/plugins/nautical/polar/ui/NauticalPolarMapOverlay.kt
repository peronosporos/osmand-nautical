package net.osmand.plus.plugins.nautical.polar.ui

import android.content.Context
import android.graphics.*
import net.osmand.data.RotatedTileBox
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.views.layers.base.OsmandMapLayer
import kotlin.math.*

class NauticalPolarMapOverlay(
    private val context: Context
) : OsmandMapLayer(context) {

    private val polarLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFF00E5FF.toInt()
    }

    private val polarFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x1800E5FF.toInt()
    }

    private val noGoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x20FF5252.toInt()
    }

    private val vmgTargetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
        color = 0xFF00E676.toInt()
    }

    private val stwVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
    }

    private val targetMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFD600.toInt()
    }

    private val polarPath = Path()
    private val noGoPath = Path()

    override fun drawInScreenPixels(): Boolean = true

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        val app = context.applicationContext as? OsmandApplication ?: return
        if (!app.settings.NAUTICAL_SHOW_POLAR_OVERLAY.get()) return
        val isNight = NauticalPlugin.isNightVision(app)
        val marineState = NauticalPlugin.engine?.marineStateFlow?.value ?: return

        val loc = app.locationProvider.lastKnownLocation ?: return
        val cx = tileBox.getPixXFromLatLon(loc.latitude, loc.longitude)
        val cy = tileBox.getPixYFromLatLon(loc.latitude, loc.longitude)

        val twsMs = marineState.windSpeedTrue ?: marineState.windSpeedApparent ?: return
        if (twsMs < 1.0) return // Skip if calm

        val polarDiagram = NauticalPlugin.getInstance()?.tacticalProcessor?.polarDiagram ?: return
        // Honesty gate: without a loaded polar the engine would synthesize a
        // generic invented curve (defaultTargetSpeed) — draw nothing instead.
        if (!polarDiagram.isLoaded) return

        // True wind direction. AWA->TWD conversion needs BOTH AWA and a live
        // heading; the old `heading ?: 0.0` assumed the bow pointed north and
        // the old final `?: 0.0` assumed wind from due north. Refuse instead.
        val windDirRad: Double = marineState.windDirectionTrue
            ?: marineState.windDirectionApparent?.let { awa ->
                marineState.headingTrue?.let { hdg -> (awa + hdg) % (2.0 * Math.PI) }
            } ?: return

        // Night vision theme adjustments
        if (isNight) {
            polarLinePaint.color = 0xFFFF1744.toInt()
            polarFillPaint.color = 0x15FF1744.toInt()
            noGoPaint.color = 0x25B71C1C.toInt()
            vmgTargetPaint.color = 0x80FF1744.toInt()
            targetMarkerPaint.color = 0xFFFF8A80.toInt()
        } else {
            polarLinePaint.color = 0xFF00E5FF.toInt()
            polarFillPaint.color = 0x1800E5FF.toInt()
            noGoPaint.color = 0x20FF5252.toInt()
            vmgTargetPaint.color = 0xFF00E676.toInt()
            targetMarkerPaint.color = 0xFFFFD600.toInt()
        }

        val pxPerMs = 12f * (tileBox.density) // Scale factor for boat speed in m/s

        // 1. Build Polar Curve Path
        polarPath.rewind()
        noGoPath.rewind()

        val optimalUpwind = polarDiagram.getOptimalUpwindTarget(twsMs)
        val optimalDownwind = polarDiagram.getOptimalDownwindTarget(twsMs)
        val upwindTwaDeg = optimalUpwind.targetTwaDeg
        val downwindTwaDeg = optimalDownwind.targetTwaDeg

        // Build No-Go Zone cone
        val upwindTwaRad = Math.toRadians(upwindTwaDeg)
        val maxNoGoR = (twsMs * 0.6 * pxPerMs).toFloat().coerceAtLeast(40f)

        val portNoGoAngle = windDirRad - upwindTwaRad
        val stbdNoGoAngle = windDirRad + upwindTwaRad

        noGoPath.moveTo(cx, cy)
        noGoPath.lineTo(cx + (maxNoGoR * sin(portNoGoAngle)).toFloat(), cy - (maxNoGoR * cos(portNoGoAngle)).toFloat())
        noGoPath.lineTo(cx + (maxNoGoR * sin(stbdNoGoAngle)).toFloat(), cy - (maxNoGoR * cos(stbdNoGoAngle)).toFloat())
        noGoPath.close()
        canvas.drawPath(noGoPath, noGoPaint)

        // Plot 360-degree polar curve lobes
        var first = true
        for (deg in 0..360 step 5) {
            val twaDeg = if (deg <= 180) deg.toDouble() else (360 - deg).toDouble()
            val speedMs = polarDiagram.getTargetSpeedDeg(twsMs, twaDeg)
            val r = (speedMs * pxPerMs).toFloat()

            val angleRad = windDirRad + Math.toRadians(deg.toDouble())
            val px = cx + (r * sin(angleRad)).toFloat()
            val py = cy - (r * cos(angleRad)).toFloat()

            if (first) {
                polarPath.moveTo(px, py)
                first = false
            } else {
                polarPath.lineTo(px, py)
            }
        }
        polarPath.close()

        canvas.drawPath(polarPath, polarFillPaint)
        canvas.drawPath(polarPath, polarLinePaint)

        // 2. Draw Optimum VMG Rays — OptimalVmgTarget is non-null (dead nullable switches removed)
        val upwindSpeedMs = optimalUpwind.targetSpeedMs
        val upwindR = (upwindSpeedMs * pxPerMs).toFloat()
        val downwindSpeedMs = optimalDownwind.targetSpeedMs
        val downwindR = (downwindSpeedMs * pxPerMs).toFloat()

        // Upwind Port & Starboard
        canvas.drawLine(cx, cy, cx + (upwindR * sin(windDirRad - upwindTwaRad)).toFloat(), cy - (upwindR * cos(windDirRad - upwindTwaRad)).toFloat(), vmgTargetPaint)
        canvas.drawLine(cx, cy, cx + (upwindR * sin(windDirRad + upwindTwaRad)).toFloat(), cy - (upwindR * cos(windDirRad + upwindTwaRad)).toFloat(), vmgTargetPaint)

        // Downwind Port & Starboard
        val downwindTwaRad = Math.toRadians(downwindTwaDeg)
        canvas.drawLine(cx, cy, cx + (downwindR * sin(windDirRad - downwindTwaRad)).toFloat(), cy - (downwindR * cos(windDirRad - downwindTwaRad)).toFloat(), vmgTargetPaint)
        canvas.drawLine(cx, cy, cx + (downwindR * sin(windDirRad + downwindTwaRad)).toFloat(), cy - (downwindR * cos(windDirRad + downwindTwaRad)).toFloat(), vmgTargetPaint)

        // 3. Live STW vector vs Target Polar Speed — honest gates only:
        // SOG is NOT substituted for STW (different frame); AWA is NOT used
        // as TWA (forbidden substitution). Without the real values the
        // performance comparison is simply not drawn.
        val currentStwMs = marineState.speedThroughWater
        val currentTwaRad = marineState.trueWindAngle
        if (currentStwMs != null && currentStwMs > 0.0) {
            val targetSpeedMs = if (currentTwaRad != null) polarDiagram.getTargetSpeedRad(twsMs, currentTwaRad) else null

            val boatHdgRad = marineState.headingTrue
                ?: (currentTwaRad?.let { windDirRad - it } ?: return)

            val actualR = (currentStwMs * pxPerMs).toFloat()

            stwVectorPaint.color = when {
                isNight -> 0xFFFF1744.toInt()
                targetSpeedMs == null -> 0xFF00E5FF.toInt() // neutral: no honest comparison possible
                targetSpeedMs > 0.1 && currentStwMs / targetSpeedMs >= 0.95 -> 0xFF00E676.toInt()
                targetSpeedMs != null && targetSpeedMs > 0.1 && currentStwMs / targetSpeedMs >= 0.80 -> 0xFFFFD600.toInt()
                else -> 0xFFFF1744.toInt()
            }

            // Draw actual boat velocity vector
            val actualX = cx + (actualR * sin(boatHdgRad)).toFloat()
            val actualY = cy - (actualR * cos(boatHdgRad)).toFloat()
            canvas.drawLine(cx, cy, actualX, actualY, stwVectorPaint)

            // Target speed ring marker along heading — only with a REAL TWA.
            if (currentTwaRad != null && targetSpeedMs != null) {
                val targetR = (targetSpeedMs * pxPerMs).toFloat()
                val targetX = cx + (targetR * sin(boatHdgRad)).toFloat()
                val targetY = cy - (targetR * cos(boatHdgRad)).toFloat()
                canvas.drawCircle(targetX, targetY, 5f * tileBox.density, targetMarkerPaint)
            }
        }
    }
}
