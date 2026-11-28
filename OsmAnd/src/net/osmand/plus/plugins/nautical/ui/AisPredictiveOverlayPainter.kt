package net.osmand.plus.plugins.nautical.ui

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import net.osmand.data.RotatedTileBox
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.shared.util.KMapUtils

/**
 * Draws predictive forward horizons (projected positions + ghost vessels)
 * and 6-minute relative motion vectors. Extracted verbatim from
 * NauticalAisLayer in the U41 god-class split round; the layer now
 * delegates here. The relative-motion math lives in the pure
 * AisRelativeMotion object (JVM-tested).
 *
 * The horizon/vector mode toggles are session-persistent (restored from
 * profile prefs by the sheet that writes them); they stay public vars so
 * existing callers keep working unchanged.
 */
class AisPredictiveOverlayPainter(private val plugin: NauticalPlugin) {

    var predictiveHorizonMinutes: Int = plugin.application.settings.NAUTICAL_AIS_PREDICTIVE_HORIZON_MIN.get()
    var isRelativeMotionVectorMode: Boolean = plugin.application.settings.NAUTICAL_AIS_RELATIVE_VECTORS.get()

    private val relativeVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
        color = 0xFFFFB300.toInt()
    }
    private val relativeArrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFB300.toInt()
    }
    private val relativeArrowPath = Path()

    private val predictiveVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
        color = 0xFF00E5FF.toInt()
    }
    private val predictiveGhostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x6000E5FF.toInt()
    }
    private val predictiveGhostStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0xFF00E5FF.toInt()
    }
    private val predictiveHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = 0xFFFF1744.toInt()
    }
    private val predictiveGhostPath = Path()

    private fun isOwnObjectHidden(ais: net.osmand.shared.aistracker.AisObject): Boolean {
        val ownMmsi = plugin.aisOwnMmsi.get()
        return (ownMmsi != 0) && (ais.mmsi == ownMmsi) && (!plugin.aisDisplayOwnPosition.get())
    }

    fun drawPredictiveForwardHorizons(canvas: Canvas, tileBox: RotatedTileBox) {
        if (predictiveHorizonMinutes <= 0) return
        val manager = plugin.aisManager ?: return
        val aisObjects = manager.getAisObjects()

        val application = plugin.application
        val isNight = NauticalPlugin.isNightVision(application)
        val density = application.resources.displayMetrics.density
        val deltaSeconds = predictiveHorizonMinutes * 60.0

        val ownLoc = application.locationProvider.lastKnownLocation
        val liveState = NauticalPlugin.engine?.getCurrentState()
        val ownLat = liveState?.latitude ?: ownLoc?.latitude ?: return
        val ownLon = liveState?.longitude ?: ownLoc?.longitude ?: return
        val ownSogMps = (liveState?.speedOverGround ?: (ownLoc?.speed?.toDouble() ?: 0.0))
        val ownCogDeg = liveState?.courseOverGroundTrue?.let { Math.toDegrees(it) } ?: (ownLoc?.bearing?.toDouble() ?: 0.0)

        predictiveVectorPaint.color = if (isNight) 0x80FF8A80.toInt() else 0x8000E5FF.toInt()
        predictiveGhostPaint.color = if (isNight) 0x50FF1744.toInt() else 0x5000E5FF.toInt()
        predictiveGhostStrokePaint.color = if (isNight) 0xFFFF1744.toInt() else 0xFF00E5FF.toInt()
        predictiveHaloPaint.color = 0xFFFF1744.toInt()

        // 1. Own-vessel projected forward position
        val ownFutureP = KMapUtils.rhumbDestinationPoint(ownLat, ownLon, ownSogMps * deltaSeconds, ownCogDeg)
        val ox1 = tileBox.getPixXFromLatLon(ownLat, ownLon)
        val oy1 = tileBox.getPixYFromLatLon(ownLat, ownLon)
        val ox2 = tileBox.getPixXFromLatLon(ownFutureP.latitude, ownFutureP.longitude)
        val oy2 = tileBox.getPixYFromLatLon(ownFutureP.latitude, ownFutureP.longitude)

        canvas.drawLine(ox1, oy1, ox2, oy2, predictiveVectorPaint)
        drawGhostVesselIcon(canvas, ox2, oy2, ownCogDeg, tileBox.rotate, density)

        val safeCpaM = plugin.aisCpaWarningDistance.get().toDouble().coerceIn(0.1, 5.0) * 1852.0
        val pulse = (kotlin.math.sin((System.currentTimeMillis() % 1000L) / 1000.0 * Math.PI * 2.0) * 0.5 + 0.5).toFloat()

        // 2. Targets projected forward positions
        for (ais in aisObjects) {
            if (isOwnObjectHidden(ais)) continue
            val pos = ais.position ?: continue
            val sogKn = ais.sog ?: 0.0
            val cogDeg = ais.cog ?: 0.0
            val sogMps = sogKn * 0.514444

            val tx1 = tileBox.getPixXFromLatLon(pos.latitude, pos.longitude)
            val ty1 = tileBox.getPixYFromLatLon(pos.latitude, pos.longitude)
            val targetFutureP = KMapUtils.rhumbDestinationPoint(pos.latitude, pos.longitude, sogMps * deltaSeconds, cogDeg)
            val tx2 = tileBox.getPixXFromLatLon(targetFutureP.latitude, targetFutureP.longitude)
            val ty2 = tileBox.getPixYFromLatLon(targetFutureP.latitude, targetFutureP.longitude)

            canvas.drawLine(tx1, ty1, tx2, ty2, predictiveVectorPaint)
            drawGhostVesselIcon(canvas, tx2, ty2, cogDeg, tileBox.rotate, density)

            val futureDistM = net.osmand.util.MapUtils.getDistance(ownFutureP.latitude, ownFutureP.longitude, targetFutureP.latitude, targetFutureP.longitude)
            if (futureDistM < safeCpaM) {
                val haloRadius = (16f + 4f * pulse) * density
                predictiveHaloPaint.alpha = ((0.5f + 0.5f * pulse) * 255).toInt()
                canvas.drawCircle(ox2, oy2, haloRadius, predictiveHaloPaint)
                canvas.drawCircle(tx2, ty2, haloRadius, predictiveHaloPaint)
            }
        }
    }

    private fun drawGhostVesselIcon(canvas: Canvas, cx: Float, cy: Float, headingDeg: Double, mapRotate: Float, density: Float) {
        val rad = Math.toRadians(headingDeg - mapRotate)
        val vSize = 10f * density
        val sinA = kotlin.math.sin(rad).toFloat()
        val cosA = kotlin.math.cos(rad).toFloat()

        predictiveGhostPath.rewind()
        predictiveGhostPath.moveTo(cx + vSize * sinA, cy - vSize * cosA)
        val rightAngle = rad + Math.toRadians(140.0)
        predictiveGhostPath.lineTo((cx + vSize * kotlin.math.sin(rightAngle)).toFloat(), (cy - vSize * kotlin.math.cos(rightAngle)).toFloat())
        predictiveGhostPath.lineTo((cx - vSize * 0.4f * sinA), (cy + vSize * 0.4f * cosA))
        val leftAngle = rad - Math.toRadians(140.0)
        predictiveGhostPath.lineTo((cx + vSize * kotlin.math.sin(leftAngle)).toFloat(), (cy - vSize * kotlin.math.cos(leftAngle)).toFloat())
        predictiveGhostPath.close()

        canvas.drawPath(predictiveGhostPath, predictiveGhostPaint)
        canvas.drawPath(predictiveGhostPath, predictiveGhostStrokePaint)
    }

    fun drawRelativeMotionVectors(canvas: Canvas, tileBox: RotatedTileBox) {
        if (!isRelativeMotionVectorMode) return
        val manager = plugin.aisManager ?: return
        val aisObjects = manager.getAisObjects()
        if (aisObjects.isEmpty()) return

        val application = plugin.application
        val isNight = NauticalPlugin.isNightVision(application)
        val density = application.resources.displayMetrics.density

        val ownLoc = application.locationProvider.lastKnownLocation
        val liveState = NauticalPlugin.engine?.getCurrentState()
        val ownLat = liveState?.latitude ?: ownLoc?.latitude ?: return
        val ownLon = liveState?.longitude ?: ownLoc?.longitude ?: return
        val ownSogMps = (liveState?.speedOverGround ?: (ownLoc?.speed?.toDouble() ?: 0.0))
        val ownCogDeg = liveState?.courseOverGroundTrue?.let { Math.toDegrees(it) } ?: (ownLoc?.bearing?.toDouble() ?: 0.0)

        relativeVectorPaint.color = if (isNight) 0xFFFF8A80.toInt() else 0xFFFFB300.toInt()
        relativeArrowHeadPaint.color = if (isNight) 0xFFFF1744.toInt() else 0xFFFF8F00.toInt()

        for (ais in aisObjects) {
            if (isOwnObjectHidden(ais)) continue
            val pos = ais.position ?: continue
            val sogKn = ais.sog ?: 0.0
            val cogDeg = ais.cog ?: 0.0
            val sogMps = sogKn * 0.514444

            val relHeadingDeg = AisRelativeMotion.relativeHeadingDeg(sogMps, cogDeg, ownSogMps, ownCogDeg) ?: continue
            val relSpeedMps = AisRelativeMotion.relativeSpeedMps(sogMps, cogDeg, ownSogMps, ownCogDeg)

            val relDistM = relSpeedMps * AisRelativeMotion.VECTOR_DURATION_SEC
            val futurePos = KMapUtils.rhumbDestinationPoint(pos.latitude, pos.longitude, relDistM, relHeadingDeg)

            val x1 = tileBox.getPixXFromLatLon(pos.latitude, pos.longitude)
            val y1 = tileBox.getPixYFromLatLon(pos.latitude, pos.longitude)
            val x2 = tileBox.getPixXFromLatLon(futurePos.latitude, futurePos.longitude)
            val y2 = tileBox.getPixYFromLatLon(futurePos.latitude, futurePos.longitude)

            canvas.drawLine(x1, y1, x2, y2, relativeVectorPaint)

            // Arrow head at relative vector end
            val headLen = 8f * density
            val angleRad = Math.toRadians(relHeadingDeg - tileBox.rotate)
            val leftRad = angleRad - Math.toRadians(150.0)
            val rightRad = angleRad + Math.toRadians(150.0)

            relativeArrowPath.rewind()
            relativeArrowPath.moveTo(x2, y2)
            relativeArrowPath.lineTo((x2 + headLen * kotlin.math.sin(leftRad)).toFloat(), (y2 - headLen * kotlin.math.cos(leftRad)).toFloat())
            relativeArrowPath.lineTo((x2 + headLen * kotlin.math.sin(rightRad)).toFloat(), (y2 - headLen * kotlin.math.cos(rightRad)).toFloat())
            relativeArrowPath.close()

            canvas.drawPath(relativeArrowPath, relativeArrowHeadPaint)
        }
    }
}
