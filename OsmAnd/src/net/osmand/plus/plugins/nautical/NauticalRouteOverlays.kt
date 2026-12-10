package net.osmand.plus.plugins.nautical

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import net.osmand.data.RotatedTileBox
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.hazard.engine.SafetyCorridorChecker
import net.osmand.plus.plugins.nautical.hazard.engine.SafetyIssue
import net.osmand.plus.plugins.nautical.hazard.engine.Severity
import net.osmand.plus.plugins.nautical.s57.S57Object
import net.osmand.plus.plugins.nautical.s57.S57PrimitiveType
import net.osmand.plus.plugins.nautical.routing.model.Waypoint
import kotlin.math.*

internal class NauticalRouteOverlays(
    private val host: NauticalMapLayer,
    private val context: Context
) {

    private val app get() = host.app
    private val safetyManager get() = host.safetyManager
    private val isochronePaint get() = host.isochronePaint
    private val polygonPath get() = host.polygonPath
    private val polarPerformancePaint get() = host.polarPerformancePaint
    private val routePaint get() = host.routePaint
    private val corridorPaint get() = host.corridorPaint
    private val layerScope get() = host.layerScope

    private var cachedSafetyIssues: List<SafetyIssue>
        get() = host.cachedSafetyIssues
        set(value) { host.cachedSafetyIssues = value }
    private var hazardousSegmentsSet: Set<Int>
        get() = host.hazardousSegmentsSet
        set(value) { host.hazardousSegmentsSet = value }
    private var lastCheckedRoute: List<Pair<Double, Double>>?
        get() = host.lastCheckedRoute
        set(value) { host.lastCheckedRoute = value }
    private var lastCheckedVesselPos: Pair<Double, Double>?
        get() = host.lastCheckedVesselPos
        set(value) { host.lastCheckedVesselPos = value }
    private var safetyCorridorChecker: SafetyCorridorChecker?
        get() = host.safetyCorridorChecker
        set(value) { host.safetyCorridorChecker = value }
    private var checkJob: Job?
        get() = host.checkJob
        set(value) { host.checkJob = value }

    private fun getPixelsPerMeter(
        tileBox: RotatedTileBox,
        lat: Double,
        lon: Double
    ): Float = host.getPixelsPerMeter(tileBox, lat, lon)

    fun drawIsochrones(canvas: Canvas, tileBox: RotatedTileBox, isochrones: List<net.osmand.plus.plugins.nautical.network.SignalKRegion>) {
        isochronePaint.alpha = 120
        isochrones.forEach { region ->
            val geometry = region.feature.geometry
            val coordinates = geometry["coordinates"] as? List<*> ?: return@forEach
            val type = geometry["type"] as? String
            
            if (type == "Polygon") {
                drawGeoJsonPolygon(canvas, tileBox, coordinates)
            } else if (type == "MultiPolygon") {
                coordinates.forEach { poly ->
                    drawGeoJsonPolygon(canvas, tileBox, poly as? List<*> ?: return@forEach)
                }
            }
        }
    }

    private fun drawGeoJsonPolygon(canvas: Canvas, tileBox: RotatedTileBox, rings: List<*>) {
        rings.forEach { ring ->
            val coords = ring as? List<*> ?: return@forEach
            polygonPath.reset()
            coords.forEachIndexed { index, coord ->
                val lonLat = coord as? List<*> ?: return@forEachIndexed
                val lon = (lonLat[0] as? Number)?.toDouble() ?: 0.0
                val lat = (lonLat[1] as? Number)?.toDouble() ?: 0.0
                val x = tileBox.getPixXFromLatLon(lat, lon)
                val y = tileBox.getPixYFromLatLon(lat, lon)
                if (index == 0) polygonPath.moveTo(x, y) else polygonPath.lineTo(x, y)
            }
            canvas.drawPath(polygonPath, isochronePaint)
        }
    }

    fun drawPolarPerformance(canvas: Canvas, tileBox: RotatedTileBox, state: net.osmand.plus.plugins.nautical.engine.MarineState, density: Float) {
        val lat = state.latitude ?: return
        val lon = state.longitude ?: return
        val targetSpeed = state.polarTargetSpeed ?: return
        val currentSpeed = state.speedThroughWater ?: state.speedOverGround ?: 0.0

        val centerX = tileBox.getPixXFromLatLon(lat, lon)
        val centerY = tileBox.getPixYFromLatLon(lat, lon)
        val pixelsPerMs = 15f * density 

        // 1. Draw Polar Curve Background Segment (Arc showing performance for nearby TWAs)
        state.polarProfile?.let { profile ->
            val tws = state.windSpeedTrue ?: return@let
            val twsList = profile.tws ?: return@let
            val twaList = profile.twa ?: return@let
            val speeds = profile.speeds ?: return@let

            // Find TWS index for interpolation
            val twsIdx = twsList.indexOfFirst { it > tws }.let { if (it == -1) twsList.size - 1 else it }.coerceAtLeast(1)
            val twsFactor = (tws - twsList[twsIdx - 1]) / (twsList[twsIdx] - twsList[twsIdx - 1]).coerceAtLeast(0.1)

            val polarPath = Path()
            twaList.forEachIndexed { i, angleDeg ->
                val angleRad = Math.toRadians(angleDeg)
                val s1 = speeds[twsIdx - 1][i]
                val s2 = speeds[twsIdx][i]
                val interpolatedSpeed = s1 + (s2 - s1) * twsFactor
                
                // Draw relative to boat heading: the polar curve background must
                // rotate by the heading; when no heading is known, keep the old
                // heading-free fallback (bow angle from north).
                val drawAngle = (state.headingTrue ?: 0.0) + angleRad
                val px = centerX + (interpolatedSpeed * pixelsPerMs * sin(drawAngle)).toFloat()
                val py = centerY - (interpolatedSpeed * pixelsPerMs * cos(drawAngle)).toFloat()
                
                if (i == 0) polarPath.moveTo(px, py) else polarPath.lineTo(px, py)
            }
            
            polarPerformancePaint.style = Paint.Style.STROKE
            polarPerformancePaint.strokeWidth = 4f * density
            polarPerformancePaint.alpha = 60
            polarPerformancePaint.color = ContextCompat.getColor(context, R.color.nautical_polar_curve)
            canvas.drawPath(polarPath, polarPerformancePaint)
        }

        // 2. Efficiency Ring
        val targetRadius = (targetSpeed * pixelsPerMs).toFloat()
        val currentRadius = (currentSpeed * pixelsPerMs).toFloat()

        polarPerformancePaint.style = Paint.Style.STROKE
        polarPerformancePaint.alpha = 100
        polarPerformancePaint.color = ContextCompat.getColor(context, R.color.nautical_polar_target)
        canvas.drawCircle(centerX, centerY, targetRadius, polarPerformancePaint)
        
        val ratio = if (targetSpeed > 0) currentSpeed / targetSpeed else 0.0
        polarPerformancePaint.alpha = 255
        polarPerformancePaint.color = if (ratio >= 0.98) ContextCompat.getColor(context, R.color.nautical_polar_excellent) else if (ratio >= 0.90) ContextCompat.getColor(context, R.color.nautical_polar_good) else if (ratio >= 0.8) ContextCompat.getColor(context, R.color.nautical_polar_fair) else ContextCompat.getColor(context, R.color.nautical_polar_poor)
        polarPerformancePaint.strokeWidth = 4f * density
        canvas.drawCircle(centerX, centerY, currentRadius, polarPerformancePaint)
    }

    fun drawNavigationPath(canvas: Canvas, tileBox: RotatedTileBox, engine: net.osmand.plus.plugins.nautical.engine.SignalKEngine, isCloseQuarters: Boolean) {
        val route = engine.getRoutePoints()
        if (route.size < 2) return
        val app = context.applicationContext as OsmandApplication
        val currentState = engine.getCurrentState()
        val vesselPos = if ((currentState.latitude != null) && (currentState.longitude != null)) {
            Pair(currentState.latitude, currentState.longitude)
        } else null
        val routeChanged = route != lastCheckedRoute
        val vesselMoved = vesselPos != null && lastCheckedVesselPos != null && 
            net.osmand.shared.util.KMapUtils.getDistance(vesselPos.first, vesselPos.second, lastCheckedVesselPos!!.first, lastCheckedVesselPos!!.second) > 50.0
        val needsRecheck = routeChanged || (vesselPos != null && (lastCheckedVesselPos == null || vesselMoved))

        if (needsRecheck && checkJob?.isActive != true) {
            checkJob = layerScope.launch(Dispatchers.Main) {
                val indexManager = NauticalPlugin.getInstance()?.s57SpatialIndex
                val safetyManager = NauticalPlugin.getInstance()?.safetyManager
                var checker = safetyCorridorChecker
                if (checker == null && indexManager != null && safetyManager != null) {
                    checker = SafetyCorridorChecker(app, indexManager, safetyManager)
                    safetyCorridorChecker = checker
                }
                val currentRoute = route.toList()
                if (checker != null) {
                    val issues = withContext(Dispatchers.IO) {
                        val waypoints = currentRoute.map { Waypoint(it.first, it.second) }
                        val corridorIssues = checker.checkCorridor(waypoints).toMutableList()
                        vesselPos?.let { pos ->
                            if (!checker.isPointSafe(pos.first, pos.second)) {
                                corridorIssues.add(SafetyIssue(-2, app.getString(R.string.nautical_collision_danger), S57Object(0L, "DANGER", S57PrimitiveType.POINT, emptyMap(), emptyList()), Severity.DANGER))
                            }
                            corridorIssues.addAll(checker.checkLookAhead(pos.first, pos.second))
                        }
                        corridorIssues
                    }
                    cachedSafetyIssues = issues
                    hazardousSegmentsSet = issues.asSequence().map { it.segmentIndex }.toSet()
                    lastCheckedRoute = currentRoute
                    lastCheckedVesselPos = vesselPos
                    NauticalPlugin.getInstance()?.requestRefresh()
                }
            }
        }

        val hazardousSegments = hazardousSegmentsSet
        // Loop-invariant lookups hoisted out of the per-segment loop (EB15-04):
        // display mode and the semantic status colors do not change per segment.
        val isSunlight = app.settings.NAUTICAL_DISPLAY_MODE.get() == net.osmand.plus.settings.enums.NauticalDisplayMode.SUNLIGHT
        val errorColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(app, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.STATUS_ERROR)
        val warningColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(app, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.STATUS_WARNING)
        // Corridor half width is also loop-invariant (EB15-04); only the
        // pixels-per-meter conversion stays inside the loop.
        val halfWidthMeters = safetyManager.getTotalCorridorWidthMeters() / 2.0
        for (i in 0 until route.size - 1) {
            val p1 = route[i]
            val p2 = route[i + 1]
            val x1 = tileBox.getPixXFromLatLon(p1.first, p1.second)
            val y1 = tileBox.getPixYFromLatLon(p1.first, p1.second)
            val x2 = tileBox.getPixXFromLatLon(p2.first, p2.second)
            val y2 = tileBox.getPixYFromLatLon(p2.first, p2.second)

            routePaint.color = if (isSunlight) Color.BLACK else (if (hazardousSegments.contains(i)) errorColor else warningColor)
            routePaint.alpha = if (isCloseQuarters && !hazardousSegments.contains(i)) 80 else 140
            val baseWidth = if (hazardousSegments.contains(i)) 12f else 6f
            routePaint.strokeWidth = baseWidth * (if (isSunlight) 2.5f else 1.0f)
            canvas.drawLine(x1, y1, x2, y2, routePaint)
            // Corridor edge lines (EB15-03: the former "if (true)" vestige was
            // unwrapped; this block is unconditional by design).
            val pixelsPerMeter = getPixelsPerMeter(tileBox, p1.first, p1.second)
            val offsetPx = (halfWidthMeters * pixelsPerMeter).toFloat()
            if (offsetPx > 0) {
                val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                val dx = (offsetPx * sin(angle)).toFloat()
                val dy = (offsetPx * cos(angle)).toFloat()
                canvas.drawLine(x1 + dx, y1 - dy, x2 + dx, y2 - dy, corridorPaint)
                canvas.drawLine(x1 - dx, y1 + dy, x2 - dx, y2 + dy, corridorPaint)
            }
        }
    }
}
