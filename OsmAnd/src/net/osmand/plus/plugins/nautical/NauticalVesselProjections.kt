package net.osmand.plus.plugins.nautical

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.content.ContextCompat
import net.osmand.data.RotatedTileBox
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.engine.SailingWorkflowState
import java.util.Locale
import kotlin.math.*

internal class NauticalVesselProjections(
    private val host: NauticalMapLayer,
    private val context: Context
) {

    private val lockIcon get() = host.lockIcon
    private val anchorIcon get() = host.anchorIcon
    private val buildingIcon get() = host.buildingIcon
    private val projectionPaint get() = host.projectionPaint
    private val cogPaint get() = host.cogPaint
    private val cmgPaint get() = host.cmgPaint
    private val currentPaint get() = host.currentPaint
    private val targetHeadingPaint get() = host.targetHeadingPaint
    private val laylinePaint get() = host.laylinePaint
    private val backingVectorPaint get() = host.backingVectorPaint
    private val slipAnglePaint get() = host.slipAnglePaint
    private val textPaint get() = host.textPaint
    private val pinPaint get() = host.pinPaint
    private val startLinePaint get() = host.startLinePaint
    private val anchorZonePaint get() = host.anchorZonePaint
    private val steeringWormPaint get() = host.steeringWormPaint

    private fun getPixelsPerMeter(
        tileBox: RotatedTileBox,
        lat: Double,
        lon: Double
    ): Float = host.getPixelsPerMeter(tileBox, lat, lon)

    private class GeodesicVectorCache {
        var lastHeading: Double? = null
        var lastLat: Double? = null
        var lastLon: Double? = null
        var lastSpeed: Double? = null
        var lastLookAhead: Int? = null
        var cachedLatLons: List<net.osmand.data.LatLon> = emptyList()
        
        var lastZoom: Float? = null
        var lastCenter31X: Int? = null
        var lastCenter31Y: Int? = null
        var lastRotate: Float? = null
        
        val cachedPath = Path()
        var lastEndX: Float = 0f
        var lastEndY: Float = 0f

        fun needsLatLonUpdate(heading: Double, lat: Double, lon: Double, speed: Double, lookAhead: Int): Boolean {
            val lh = lastHeading ?: return true
            val llat = lastLat ?: return true
            val llon = lastLon ?: return true
            val lspd = lastSpeed ?: return true
            val lla = lastLookAhead ?: return true

            return (abs(heading - lh) > Math.toRadians(0.5)) ||
                (abs(lat - llat) > 0.0001) ||
                (abs(lon - llon) > 0.0001) ||
                (abs(speed - lspd) > 0.1) ||
                (lookAhead != lla)
        }

        fun needsPixelUpdate(tileBox: RotatedTileBox): Boolean {
            val lz = lastZoom ?: return true
            val lcx = lastCenter31X ?: return true
            val lcy = lastCenter31Y ?: return true
            val lrot = lastRotate ?: return true
            
            val zoom = tileBox.zoom + tileBox.zoomFloatPart.toFloat()
            return (abs(zoom - lz) > 0.1f) ||
                (tileBox.center31X != lcx) ||
                (tileBox.center31Y != lcy) ||
                (abs(tileBox.rotate - lrot) > 0.01f)
        }

        fun updateLatLons(heading: Double, lat: Double, lon: Double, speed: Double, lookAhead: Int, latLons: List<net.osmand.data.LatLon>) {
            lastHeading = heading
            lastLat = lat
            lastLon = lon
            lastSpeed = speed
            lastLookAhead = lookAhead
            cachedLatLons = latLons
        }

        fun updatePixels(tileBox: RotatedTileBox) {
            val zoom = tileBox.zoom + tileBox.zoomFloatPart.toFloat()
            lastZoom = zoom
            lastCenter31X = tileBox.center31X
            lastCenter31Y = tileBox.center31Y
            lastRotate = tileBox.rotate
            
            cachedPath.reset()
            if (cachedLatLons.isNotEmpty()) {
                val start = cachedLatLons.first()
                cachedPath.moveTo(
                tileBox.getPixXFromLatLon(start.latitude, start.longitude), 
                tileBox.getPixYFromLatLon(start.latitude, start.longitude),
            )
                for (i in 1 until cachedLatLons.size) {
                    val p = cachedLatLons[i]
                    cachedPath.lineTo(
                        tileBox.getPixXFromLatLon(p.latitude, p.longitude), 
                        tileBox.getPixYFromLatLon(p.latitude, p.longitude),
                    )
                }
                val end = cachedLatLons.last()
                lastEndX = tileBox.getPixXFromLatLon(end.latitude, end.longitude)
                lastEndY = tileBox.getPixYFromLatLon(end.latitude, end.longitude)
            }
        }
    }

    private val headingCache = GeodesicVectorCache()
    private val cogCache = GeodesicVectorCache()
    private val cmgCache = GeodesicVectorCache()
    private val currentCache = GeodesicVectorCache()
    private val targetHdgCache = GeodesicVectorCache()

    fun drawVesselProjections(
        canvas: Canvas,
        tileBox: RotatedTileBox,
        engine: net.osmand.plus.plugins.nautical.engine.SignalKEngine,
        settings: net.osmand.plus.settings.backend.OsmandSettings,
        isSunlight: Boolean
    ) {
        val state = engine.getCurrentState()
        val lat = state.latitude ?: return
        val lon = state.longitude ?: return
        
        val plugin = NauticalPlugin.getInstance()
        val workflow = plugin?.workflowEngine?.currentWorkflow?.value ?: SailingWorkflowState.TACTICAL_PASSAGE
        val isCloseQuarters = workflow == SailingWorkflowState.CLOSE_QUARTERS
        
        val lookAheadMin = if (isCloseQuarters) 2 else settings.NAUTICAL_LOOK_AHEAD_TIME.get()
        val lookAheadSec = lookAheadMin * 60.0

        val startX = tileBox.getPixXFromLatLon(lat, lon)
        val startY = tileBox.getPixYFromLatLon(lat, lon)
        
        if (startX < -1000 || startX > canvas.width + 1000 || startY < -1000 || startY > canvas.height + 1000) {
            return
        }

        val minSpeedForVector = if (isCloseQuarters) 0.25 else 0.0
        val mercatorScale = 1.0 / cos(Math.toRadians(lat)).coerceAtLeast(0.01)
        val arrowheadScale = (tileBox.density * mercatorScale).toFloat()

        val hdg = state.headingTrue
        if (hdg != null) {
            val speed = max(state.speedThroughWater ?: state.speedOverGround ?: 0.0, minSpeedForVector)
            var changed = false
            if (headingCache.needsLatLonUpdate(hdg, lat, lon, speed, lookAheadMin)) {
                val dist = speed * lookAheadSec
                headingCache.updateLatLons(hdg, lat, lon, speed, lookAheadMin, generateGeodesicLatLons(lat, lon, dist, Math.toDegrees(hdg)))
                changed = true
            }
            if (changed || headingCache.needsPixelUpdate(tileBox)) {
                headingCache.updatePixels(tileBox)
            }
            if (settings.NAUTICAL_SHOW_HEADING_LINE.get()) {
                canvas.drawPath(headingCache.cachedPath, projectionPaint)
            }
        }

        val cog = state.courseOverGroundTrue
        if (cog != null) {
            val sog = state.speedOverGround ?: 0.0
            val speed = max(sog, minSpeedForVector)
            var changed = false
            if (cogCache.needsLatLonUpdate(cog, lat, lon, speed, lookAheadMin)) {
                val dist = speed * lookAheadSec
                cogCache.updateLatLons(cog, lat, lon, speed, lookAheadMin, generateGeodesicLatLons(lat, lon, dist, Math.toDegrees(cog)))
                changed = true
            }
            if (changed || cogCache.needsPixelUpdate(tileBox)) {
                cogCache.updatePixels(tileBox)
            }
            if (settings.NAUTICAL_SHOW_COG_LINE.get()) {
                canvas.drawPath(cogCache.cachedPath, cogPaint)
                drawArrowHead(canvas, startX, startY, cogCache.lastEndX, cogCache.lastEndY, cogPaint, arrowheadScale)
            }
        }

        if (settings.NAUTICAL_SHOW_CMG_LINE.get()) {
             val stw = state.speedThroughWater
             val hdgTrue = state.headingTrue
             val leeway = state.leeway ?: 0.0
             val drift = state.drift
             val set = state.setTrue

             if (stw != null && hdgTrue != null && drift != null && set != null) {
                 val hdgL = hdgTrue + leeway
                 val v1x = stw * sin(hdgL)
                 val v1y = stw * cos(hdgL)
                 val v2x = drift * sin(set)
                 val v2y = drift * cos(set)
                 
                 val vrx = v1x + v2x
                 val vry = v1y + v2y
                 
                 val predictedSog = sqrt(vrx * vrx + vry * vry)
                 val predictedCmg = (atan2(vrx, vry) + 2 * PI) % (2 * PI)

                 var changed = false
                 if (cmgCache.needsLatLonUpdate(predictedCmg, lat, lon, predictedSog, lookAheadMin)) {
                     val dist = predictedSog * lookAheadSec
                     cmgCache.updateLatLons(predictedCmg, lat, lon, predictedSog, lookAheadMin, generateGeodesicLatLons(lat, lon, dist, Math.toDegrees(predictedCmg)))
                     changed = true
                 }
                 if (changed || cmgCache.needsPixelUpdate(tileBox)) {
                     cmgCache.updatePixels(tileBox)
                 }
                 canvas.drawPath(cmgCache.cachedPath, cmgPaint)
                 drawArrowHead(canvas, startX, startY, cmgCache.lastEndX, cmgCache.lastEndY, cmgPaint, arrowheadScale)
             }
        }

        if (hdg != null && cog != null && (state.speedOverGround ?: 0.0) > 0.5) {
            var diff = Math.toDegrees(cog - hdg)
            while (diff > 180) diff -= 360
            while (diff < -180) diff += 360
            
            if (abs(diff) > 1.0) {
                canvas.drawLine(headingCache.lastEndX, headingCache.lastEndY, cogCache.lastEndX, cogCache.lastEndY, slipAnglePaint)
                val midX = (headingCache.lastEndX + cogCache.lastEndX) / 2
                val midY = (headingCache.lastEndY + cogCache.lastEndY) / 2
                val density = context.resources.displayMetrics.density
                val oldSize = textPaint.textSize
                textPaint.textSize = 32f * density
                canvas.drawText(String.format(Locale.US, "%.1f°", diff), midX, midY - 20f * density, textPaint)
                textPaint.textSize = oldSize
            }
        }

        if (settings.NAUTICAL_SHOW_CURRENT_VECTOR.get()) {
            val set = state.setTrue
            val drift = state.drift
            if ((set != null) && (drift != null)) {
                var changed = false
                if (currentCache.needsLatLonUpdate(set, lat, lon, drift, lookAheadMin)) {
                    val dist = drift * lookAheadSec
                    currentCache.updateLatLons(set, lat, lon, drift, lookAheadMin, generateGeodesicLatLons(lat, lon, dist, Math.toDegrees(set)))
                    changed = true
                }
                if (changed || currentCache.needsPixelUpdate(tileBox)) {
                    currentCache.updatePixels(tileBox)
                }
                canvas.drawPath(currentCache.cachedPath, currentPaint)
                drawArrowHead(canvas, startX, startY, currentCache.lastEndX, currentCache.lastEndY, currentPaint, arrowheadScale)
            }
        }

        val targetHdg = state.targetHeading
        if (targetHdg != null && state.autopilotState.lowercase(Locale.US) != "standby") {
            val speed = max(state.speedThroughWater ?: state.speedOverGround ?: 5.0, minSpeedForVector)
            var changed = false
            if (targetHdgCache.needsLatLonUpdate(targetHdg, lat, lon, speed, lookAheadMin)) {
                val dist = speed * lookAheadSec
                targetHdgCache.updateLatLons(targetHdg, lat, lon, speed, lookAheadMin, generateGeodesicLatLons(lat, lon, dist, Math.toDegrees(targetHdg)))
                changed = true
            }
            if (changed || targetHdgCache.needsPixelUpdate(tileBox)) {
                targetHdgCache.updatePixels(tileBox)
            }
            canvas.drawPath(targetHdgCache.cachedPath, targetHeadingPaint)
            drawArrowHead(canvas, startX, startY, targetHdgCache.lastEndX, targetHdgCache.lastEndY, targetHeadingPaint, arrowheadScale)
        }

        // 5. Laylines Fallback (Simple/Infinite)
        plugin?.tacticalProcessor?.let { tactical ->
            tactical.portLaylineEnd?.let { end ->
                canvas.drawLine(startX, startY, tileBox.getPixXFromLatLon(end.first, end.second), tileBox.getPixYFromLatLon(end.first, end.second), laylinePaint)
            }
            tactical.starboardLaylineEnd?.let { end ->
                canvas.drawLine(startX, startY, tileBox.getPixXFromLatLon(end.first, end.second), tileBox.getPixYFromLatLon(end.first, end.second), laylinePaint)
            }
        }

        val rot = state.rateOfTurn
        val sog = state.speedOverGround
        val heading = state.headingTrue
        if (rot != null && sog != null && heading != null && abs(rot) > 0.001 && sog > 0.5) {
            drawSteeringWorm(canvas, tileBox, lat, lon, heading, sog, rot, isSunlight)
        }

        plugin?.tacticalStartManager?.let { start ->
            start.portPin?.let { p ->
                drawPin(canvas, tileBox, p.first, p.second, "P", ContextCompat.getColor(context, R.color.nautical_map_start_pin_port), isSunlight)
            }
            start.starboardPin?.let { s ->
                drawPin(canvas, tileBox, s.first, s.second, "S", ContextCompat.getColor(context, R.color.nautical_map_start_pin_starboard), isSunlight)
            }
            val p = start.portPin
            val s = start.starboardPin
            if (p != null && s != null) {
                drawStartLine(canvas, tileBox, p.first, p.second, s.first, s.second, isSunlight)
            }
        }

        val anchorLat = settings.NAUTICAL_ANCHOR_LAT.get()
        val anchorLon = settings.NAUTICAL_ANCHOR_LON.get()
        var anchorRadius = settings.NAUTICAL_ANCHOR_RADIUS.get()
        if (anchorLat != 0.0 && settings.NAUTICAL_SHOW_ANCHOR_ZONE.get()) {
            if (anchorRadius <= 0f) {
                val depth = settings.NAUTICAL_ANCHOR_DEPTH.get().toDouble()
                val scopeRatio = settings.NAUTICAL_ANCHOR_SCOPE_RATIO.get().toDouble().coerceAtLeast(1.0)
                val safetyMargin = settings.NAUTICAL_ANCHOR_SAFETY_MARGIN.get().toDouble()
                val bowOffset = settings.NAUTICAL_ANCHOR_BOW_OFFSET.get().toDouble()
                anchorRadius = ((depth * scopeRatio) + safetyMargin + bowOffset).toFloat().coerceAtLeast(15.0f)
            }
            if (anchorRadius > 0f) {
                drawAnchorZone(canvas, tileBox, anchorLat, anchorLon, anchorRadius.toDouble(), isSunlight)
            }
        }

        val previewLat = settings.NAUTICAL_ANCHOR_PREVIEW_LAT.get()
        val previewLon = settings.NAUTICAL_ANCHOR_PREVIEW_LON.get()
        val previewRadius = settings.NAUTICAL_ANCHOR_PREVIEW_RADIUS.get()
        if (previewLat != 0.0 && previewRadius > 0) {
            drawAnchorPreviewZone(canvas, tileBox, previewLat, previewLon, previewRadius.toDouble(), isSunlight)
        }

        val activeManeuver = plugin?.maneuverManager?.activeManeuver
        if (activeManeuver is net.osmand.plus.plugins.nautical.maneuvers.MedMooringManeuver) {
             val hdgT = state.headingTrue ?: 0.0
             val sternHdg = hdgT + PI
             val dist = if (!activeManeuver.targetLat.isNaN()) {
                 net.osmand.shared.util.KMapUtils.getDistance(lat, lon, activeManeuver.targetLat, activeManeuver.targetLon)
             } else 50.0
             
             val backingDistance = (dist * 1.2).coerceIn(10.0, 100.0)
             val sternPath = generateGeodesicLatLons(lat, lon, backingDistance, Math.toDegrees(sternHdg))
             
             val path = Path()
             path.moveTo(startX, startY)
             for (p in sternPath) {
                 path.lineTo(
                     tileBox.getPixXFromLatLon(p.latitude, p.longitude),
                     tileBox.getPixYFromLatLon(p.latitude, p.longitude),
                 )
             }
             canvas.drawPath(path, backingVectorPaint)
             
             val aLat = activeManeuver.anchorDropLat
             val aLon = activeManeuver.anchorDropLon
             if (!aLat.isNaN() && !aLon.isNaN()) {
                 anchorIcon?.let { icon ->
                     val iconDensity = context.resources.displayMetrics.density
                     val size = (24 * iconDensity).toInt()
                     val px = tileBox.getPixXFromLatLon(aLat, aLon)
                     val py = tileBox.getPixYFromLatLon(aLat, aLon)
                     icon.setBounds((px - size / 2).toInt(), (py - size / 2).toInt(), (px + size / 2).toInt(), (py + size / 2).toInt())
                     icon.setTint(if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_icon_alert))
                     icon.draw(canvas)
                 }
             }
        }

        val isTouchLocked = plugin?.workflowManager?.getScreenTouchLockManager()?.isTouchLockActive?.value ?: false
        if (isTouchLocked) {
            lockIcon?.let { icon ->
                val iconDensity = context.resources.displayMetrics.density
                val size = (48 * iconDensity).toInt()
                val margin = (16 * iconDensity).toInt()
                val left = tileBox.pixWidth - size - margin
                val top = tileBox.pixHeight - size - margin
                icon.setBounds(left, top, left + size, top + size)
                icon.setTint(if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_icon_alert))
                icon.draw(canvas)
            }
        }

        if (activeManeuver is net.osmand.plus.plugins.nautical.maneuvers.DockingManeuver) {
            val dLat = activeManeuver.targetLat
            val dLon = activeManeuver.targetLon
            if (dLat != 0.0) {
                buildingIcon?.let { icon ->
                    val iconDensity = context.resources.displayMetrics.density
                    val size = (32 * iconDensity).toInt()
                    val px = tileBox.getPixXFromLatLon(dLat, dLon)
                    val py = tileBox.getPixYFromLatLon(dLat, dLon)
                    icon.setBounds((px - size / 2).toInt(), (py - size / 2).toInt(), (px + size / 2).toInt(), (py + size / 2).toInt())
                    icon.setTint(if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_icon_gold))
                    icon.draw(canvas)
                }
            }
        }
    }

    private fun drawPin(canvas: Canvas, tileBox: RotatedTileBox, lat: Double, lon: Double, label: String, color: Int, isSunlight: Boolean) {
        val px = tileBox.getPixXFromLatLon(lat, lon)
        val py = tileBox.getPixYFromLatLon(lat, lon)
        pinPaint.color = if (isSunlight) Color.BLACK else color
        canvas.drawCircle(px, py, 15f, pinPaint)
        pinPaint.color = if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_text)
        canvas.drawText(label, px, py - 25f, pinPaint)
    }

    private fun drawStartLine(canvas: Canvas, tileBox: RotatedTileBox, pLat: Double, pLon: Double, sLat: Double, sLon: Double, isSunlight: Boolean) {
        val px = tileBox.getPixXFromLatLon(pLat, pLon)
        val py = tileBox.getPixYFromLatLon(pLat, pLon)
        val sx = tileBox.getPixXFromLatLon(sLat, sLon)
        val sy = tileBox.getPixYFromLatLon(sLat, sLon)
        startLinePaint.color = if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_start_line)
        canvas.drawLine(px, py, sx, sy, startLinePaint)
    }

    private fun drawAnchorZone(canvas: Canvas, tileBox: RotatedTileBox, lat: Double, lon: Double, radiusMeters: Double, isSunlight: Boolean) {
        val px = tileBox.getPixXFromLatLon(lat, lon)
        val py = tileBox.getPixYFromLatLon(lat, lon)
        val pixelsPerMeter = getPixelsPerMeter(tileBox, lat, lon)
        val radiusPx = (radiusMeters * pixelsPerMeter).toFloat()
        anchorZonePaint.color = if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_anchor_zone)
        // Set style explicitly: drawAnchorPreviewZone must not leak a different style into this paint.
        anchorZonePaint.style = Paint.Style.STROKE
        canvas.drawCircle(px, py, radiusPx, anchorZonePaint)
        canvas.drawCircle(px, py, 10f * context.resources.displayMetrics.density, anchorZonePaint)
    }

    private fun drawAnchorPreviewZone(canvas: Canvas, tileBox: RotatedTileBox, lat: Double, lon: Double, radiusMeters: Double, isSunlight: Boolean) {
        val px = tileBox.getPixXFromLatLon(lat, lon)
        val py = tileBox.getPixYFromLatLon(lat, lon)
        val pixelsPerMeter = getPixelsPerMeter(tileBox, lat, lon)
        val radiusPx = (radiusMeters * pixelsPerMeter).toFloat()
        anchorZonePaint.color = if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_anchor_zone_preview)
        anchorZonePaint.style = Paint.Style.STROKE
        // Stroke width intentionally inherited from the per-frame setup
        // (4f * density * strokeScale); the old raw 5f overwrite broke density scaling.
        canvas.drawCircle(px, py, radiusPx, anchorZonePaint)
        canvas.drawCircle(px, py, 15f * context.resources.displayMetrics.density, anchorZonePaint)
    }

    private fun drawSteeringWorm(canvas: Canvas, tileBox: RotatedTileBox, lat: Double, lon: Double, heading: Double, sog: Double, rot: Double, isSunlight: Boolean) {
        val wormPath = Path()
        wormPath.moveTo(tileBox.getPixXFromLatLon(lat, lon), tileBox.getPixYFromLatLon(lat, lon))
        // Task: Reduced complexity for maneuvering prediction (15 -> 8 steps)
        val steps = 8
        val duration = 30.0
        val dt = duration / steps
        var curLat = lat
        var curLon = lon
        var curHdg = heading
        repeat(steps) {
            val dist = sog * dt
            val endPoint = net.osmand.util.MapUtils.greatCircleDestinationPoint(curLat, curLon, dist, Math.toDegrees(curHdg + rot * dt / 2))
            curLat = endPoint.latitude
            curLon = endPoint.longitude
            curHdg += rot * dt
            wormPath.lineTo(tileBox.getPixXFromLatLon(curLat, curLon), tileBox.getPixYFromLatLon(curLat, curLon))
        }
        steeringWormPaint.color = if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_steering_worm)
        canvas.drawPath(wormPath, steeringWormPaint)
    }

    private fun generateGeodesicLatLons(startLat: Double, startLon: Double, dist: Double, bearingDeg: Double, segments: Int = 5): List<net.osmand.data.LatLon> {
        val list = mutableListOf<net.osmand.data.LatLon>()
        list.add(net.osmand.data.LatLon(startLat, startLon))
        val endPoint = net.osmand.util.MapUtils.greatCircleDestinationPoint(startLat, startLon, dist, bearingDeg)
        for (i in 1..segments) {
            val coeff = i.toDouble() / segments
            list.add(net.osmand.util.MapUtils.calculateIntermediatePoint(startLat, startLon, endPoint.latitude, endPoint.longitude, coeff))
        }
        return list
    }

    private fun drawArrowHead(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint, scale: Float = 1.0f) {
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val headLength = 30f * scale
        val headAngle = PI / 6
        val p1x = x2 - headLength * cos(angle - headAngle).toFloat()
        val p1y = y2 - headLength * sin(angle - headAngle).toFloat()
        val p2x = x2 - headLength * cos(angle + headAngle).toFloat()
        val p2y = y2 - headLength * sin(angle + headAngle).toFloat()
        canvas.drawLine(x2, y2, p1x, p1y, paint)
        canvas.drawLine(x2, y2, p2x, p2y, paint)
    }
}
