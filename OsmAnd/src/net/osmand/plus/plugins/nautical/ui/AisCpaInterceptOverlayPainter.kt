package net.osmand.plus.plugins.nautical.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import net.osmand.data.RotatedTileBox
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.AisCpaThreatRules
import net.osmand.shared.aistracker.AisObjectConstants
import java.util.concurrent.ConcurrentHashMap

/**
 * Draws CPA intercept vectors, pulsing collision markers and CPA distance
 * badges for dangerous AIS targets. Extracted verbatim from NauticalAisLayer
 * in the U41 god-class split round; the layer now delegates here.
 */
class AisCpaInterceptOverlayPainter(private val plugin: NauticalPlugin) {

    // Preallocated CPA Intercept Vector rendering resources for zero per-frame allocations
    private val cpaVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = 0xFFFF1744.toInt() // High-visibility danger red vector
        pathEffect = DashPathEffect(floatArrayOf(16f, 8f), 0f)
    }

    private val cpaConnectingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = 0xFFFF5252.toInt()
        pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
    }

    private val cpaDiamondPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCCFF1744.toInt()
    }

    private val cpaDiamondStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.WHITE
    }

    private val cpaRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFF1744.toInt()
        alpha = 160
    }

    private val cpaRingStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.WHITE
    }

    private val cpaRingCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val cpaBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xDD1E0000.toInt() // Dark red-black badge background
    }

    private val cpaBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = 0xFFFF5252.toInt()
    }

    private val cpaBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val cpaVectorPath = Path()
    private val cpaConnectingPath = Path()
    private val cpaDiamondPath = Path()
    private val cpaBadgeRect = RectF()
    private val cpaLabelCache = ConcurrentHashMap<Int, String>()
    private val cpaLastDistCache = ConcurrentHashMap<Int, Float>()

    fun clearCaches() {
        cpaLabelCache.clear()
        cpaLastDistCache.clear()
    }

    fun onTargetRemoved(mmsi: Int) {
        cpaLabelCache.remove(mmsi)
        cpaLastDistCache.remove(mmsi)
    }

    private fun isOwnObjectHidden(ais: net.osmand.shared.aistracker.AisObject): Boolean {
        val ownMmsi = plugin.aisOwnMmsi.get()
        return (ownMmsi != 0) && (ais.mmsi == ownMmsi) && (!plugin.aisDisplayOwnPosition.get())
    }

    private fun getCpaLabel(mmsi: Int, cpaNm: Float): String {
        val lastDist = cpaLastDistCache[mmsi]
        if (lastDist != null && kotlin.math.abs(lastDist - cpaNm) < 0.05f) {
            val cached = cpaLabelCache[mmsi]
            if (cached != null) return cached
        }
        val label = plugin.application.getString(
            R.string.nautical_cpa_fmt,
            plugin.application.getString(R.string.nautical_fmt_nm1, cpaNm)
        )
        cpaLastDistCache[mmsi] = cpaNm
        cpaLabelCache[mmsi] = label
        return label
    }

    fun draw(canvas: Canvas, tileBox: RotatedTileBox) {
        val manager = plugin.aisManager ?: return
        val aisObjects = manager.getAisObjects()
        if (aisObjects.isEmpty()) return

        val application = plugin.application
        val isNight = NauticalPlugin.isNightVision(application)
        cpaVectorPaint.color = 0xFFFF1744.toInt()
        cpaConnectingPaint.color = if (isNight) 0xFFFF5252.toInt() else 0xFFFF5722.toInt()
        cpaDiamondPaint.color = if (isNight) 0xCCFF1744.toInt() else 0xCCFF1744.toInt()
        cpaDiamondStrokePaint.color = if (isNight) 0xFFFF8A80.toInt() else Color.WHITE
        cpaRingPaint.color = 0xFFFF1744.toInt()
        cpaRingStrokePaint.color = if (isNight) 0xFFFF8A80.toInt() else Color.WHITE
        cpaRingCenterPaint.color = if (isNight) 0xFFFF1744.toInt() else Color.WHITE
        cpaBadgeBgPaint.color = if (isNight) 0xEE120000.toInt() else 0xDD1E0000.toInt()
        cpaBadgeStrokePaint.color = if (isNight) 0xFFFF1744.toInt() else 0xFFFF5252.toInt()
        cpaBadgeTextPaint.color = if (isNight) 0xFFFF8A80.toInt() else Color.WHITE

        val density = application.resources.displayMetrics.density
        val baseRingRadius = 6f * density // 12dp diameter -> 6dp radius
        val now = System.currentTimeMillis()
        val pulsePhase = (now % 1000L) / 1000f
        val pulseFactor = kotlin.math.sin(pulsePhase * Math.PI * 2.0).toFloat()
        val pulseRadius = baseRingRadius + (2f * density * pulseFactor.coerceAtLeast(0f))
        val pulseAlpha = (140 + 100 * pulseFactor).toInt().coerceIn(60, 240)
        cpaRingPaint.alpha = pulseAlpha
        cpaDiamondPaint.alpha = pulseAlpha

        val cpaWarningDist = plugin.aisCpaWarningDistance.get().toDouble()
        val cpaWarningTimeMinutes = plugin.aisCpaWarningTime.get().toDouble()

        val ownLoc = application.locationProvider.lastKnownLocation
        val liveState = NauticalPlugin.engine?.getCurrentState()
        val ownLat = liveState?.latitude ?: ownLoc?.latitude
        val ownLon = liveState?.longitude ?: ownLoc?.longitude
        val ownSogMps = (liveState?.speedOverGround ?: (ownLoc?.speed?.toDouble() ?: 0.0))
        // courseOverGroundTrue is RADIANS (MarineState convention); the
        // fallback below passes degrees into MapUtils.rhumbDestinationPoint,
        // so convert like AisPredictiveOverlayPainter does, or the own-vessel
        // CPA position lands at a ~rad*57 wrong bearing.
        val ownCogDeg = liveState?.courseOverGroundTrue?.let { Math.toDegrees(it) } ?: (ownLoc?.bearing?.toDouble() ?: 0.0)

        for (ais in aisObjects) {
            if (isOwnObjectHidden(ais)) continue
            val pos = ais.position ?: continue

            val extras = manager.getAisExtras(ais.mmsi)
            val hasCpaWarning = extras.hasCpaWarning
            val isThreatDist = ais.cpa.valid && ais.cpa.cpa <= cpaWarningDist
            val isThreatTime = ais.cpa.valid && AisCpaThreatRules.isThreat(ais.cpa.cpa.toDouble(), ais.cpa.tcpa * 3600.0, cpaWarningDist, cpaWarningTimeMinutes)
            val isDangerous = hasCpaWarning || (extras.threatLevel >= 2) || (ais.isMovable() && isThreatDist && isThreatTime && ais.cpa.t1 >= 0 && ais.cpa.t2 >= 0)

            if (!isDangerous && !hasCpaWarning) continue

            val tcpaSec = ais.cpa.tcpa * 3600.0

            // 1. Calculate & project target vessel future position at t = TCPA
            val targetCpaLat: Double
            val targetCpaLon: Double
            val cpaPos2 = ais.cpa.cpaPos2
            if (cpaPos2 != null && cpaPos2.latitude != AisObjectConstants.INVALID_LAT && cpaPos2.longitude != AisObjectConstants.INVALID_LON) {
                targetCpaLat = cpaPos2.latitude
                targetCpaLon = cpaPos2.longitude
            } else if (ais.cpa.valid && ais.cpa.tcpa > 0 && ais.sog > 0 && ais.cog != AisObjectConstants.INVALID_COG) {
                val speedMs = ais.sog * 1852.0 / 3600.0
                val distM = speedMs * tcpaSec
                val dest = net.osmand.util.MapUtils.rhumbDestinationPoint(pos.latitude, pos.longitude, distM, ais.cog)
                targetCpaLat = dest.latitude
                targetCpaLon = dest.longitude
            } else {
                continue
            }

            // 2. Calculate own-vessel future position at t = TCPA
            var ownCpaLat: Double? = null
            var ownCpaLon: Double? = null
            val cpaPos1 = ais.cpa.cpaPos1
            if (cpaPos1 != null && cpaPos1.latitude != AisObjectConstants.INVALID_LAT && cpaPos1.longitude != AisObjectConstants.INVALID_LON) {
                ownCpaLat = cpaPos1.latitude
                ownCpaLon = cpaPos1.longitude
            } else if (ownLat != null && ownLon != null && tcpaSec > 0) {
                val ownDistM = ownSogMps * tcpaSec
                val ownDest = net.osmand.util.MapUtils.rhumbDestinationPoint(ownLat, ownLon, ownDistM, ownCogDeg)
                ownCpaLat = ownDest.latitude
                ownCpaLon = ownDest.longitude
            }

            val targetStartX = tileBox.getPixXFromLatLon(pos.latitude, pos.longitude)
            val targetStartY = tileBox.getPixYFromLatLon(pos.latitude, pos.longitude)
            val targetEndX = tileBox.getPixXFromLatLon(targetCpaLat, targetCpaLon)
            val targetEndY = tileBox.getPixYFromLatLon(targetCpaLat, targetCpaLon)

            // 3. Draw dashed danger vector from target to its CPA position
            cpaVectorPath.reset()
            cpaVectorPath.moveTo(targetStartX, targetStartY)
            cpaVectorPath.lineTo(targetEndX, targetEndY)
            canvas.drawPath(cpaVectorPath, cpaVectorPaint)

            // 4. Draw connecting segment between own-vessel at TCPA and target at TCPA
            if (ownCpaLat != null && ownCpaLon != null) {
                val ownEndX = tileBox.getPixXFromLatLon(ownCpaLat, ownCpaLon)
                val ownEndY = tileBox.getPixYFromLatLon(ownCpaLat, ownCpaLon)

                cpaConnectingPath.reset()
                cpaConnectingPath.moveTo(ownEndX, ownEndY)
                cpaConnectingPath.lineTo(targetEndX, targetEndY)
                canvas.drawPath(cpaConnectingPath, cpaConnectingPaint)

                // 5. Draw pulsing collision warning diamond at the CPA intersection/midpoint
                val midX = (ownEndX + targetEndX) / 2f
                val midY = (ownEndY + targetEndY) / 2f
                val diamondSize = 8f * density * (1f + 0.3f * pulseFactor.coerceAtLeast(0f))

                cpaDiamondPath.reset()
                cpaDiamondPath.moveTo(midX, midY - diamondSize)
                cpaDiamondPath.lineTo(midX + diamondSize, midY)
                cpaDiamondPath.lineTo(midX, midY + diamondSize)
                cpaDiamondPath.lineTo(midX - diamondSize, midY)
                cpaDiamondPath.close()

                canvas.drawPath(cpaDiamondPath, cpaDiamondPaint)
                canvas.drawPath(cpaDiamondPath, cpaDiamondStrokePaint)
            }

            // 6. Draw pulsating red ring (12dp diameter) at the CPA coordinate
            canvas.drawCircle(targetEndX, targetEndY, pulseRadius, cpaRingPaint)
            canvas.drawCircle(targetEndX, targetEndY, pulseRadius, cpaRingStrokePaint)
            canvas.drawCircle(targetEndX, targetEndY, 2.5f * density, cpaRingCenterPaint)

            // 7. Draw CPA distance badge: "CPA: x.x NM"
            val cpaDistNm = if (ais.cpa.valid && ais.cpa.cpa != AisObjectConstants.INVALID_CPA) ais.cpa.cpa else 0f
            val label = getCpaLabel(ais.mmsi, cpaDistNm)

            val textWidth = cpaBadgeTextPaint.measureText(label)
            val textHeight = cpaBadgeTextPaint.textSize
            val badgePaddingH = 8f * density
            val badgePaddingV = 4f * density
            val badgeWidth = textWidth + (badgePaddingH * 2f)
            val badgeHeight = textHeight + (badgePaddingV * 2f)

            val badgeLeft = targetEndX + pulseRadius + (6f * density)
            val badgeTop = targetEndY - (badgeHeight / 2f)

            cpaBadgeRect.set(badgeLeft, badgeTop, badgeLeft + badgeWidth, badgeTop + badgeHeight)
            canvas.drawRoundRect(cpaBadgeRect, 6f * density, 6f * density, cpaBadgeBgPaint)
            canvas.drawRoundRect(cpaBadgeRect, 6f * density, 6f * density, cpaBadgeStrokePaint)
            canvas.drawText(label, badgeLeft + badgePaddingH, badgeTop + badgePaddingV + (textHeight * 0.8f), cpaBadgeTextPaint)
        }
    }
}
