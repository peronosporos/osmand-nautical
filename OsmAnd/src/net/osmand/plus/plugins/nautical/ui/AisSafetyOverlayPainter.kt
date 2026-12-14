package net.osmand.plus.plugins.nautical.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import net.osmand.data.RotatedTileBox
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.shared.extensions.toDegrees

/**
 * Draws the own-vessel guard zone ring and the collision-course wedge
 * overlay. Extracted verbatim from NauticalAisLayer in the U41 god-class
 * split round; the layer now delegates here. The wedge band math lives in
 * the pure AisCollisionWedgeGeometry object (JVM-tested).
 */
class AisSafetyOverlayPainter(private val plugin: NauticalPlugin) {

    private val guardZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        color = 0xFFFFA000.toInt()
    }
    private val guardZoneFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x12FFA000.toInt()
    }
    private val guardZoneAlertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = 0xFFFF1744.toInt()
    }

    private val collisionWedgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x35FF1744.toInt()
    }
    private val collisionWedgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
        color = 0xFFFF1744.toInt()
    }
    private val evasionArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFF00E676.toInt()
    }
    private val collisionWedgeRect = RectF()
    private val collisionWedgePath = Path()

    private fun isOwnObject(ais: net.osmand.shared.aistracker.AisObject): Boolean {
        val ownMmsi = plugin.aisOwnMmsi.get()
        return (ownMmsi != 0) && (ais.mmsi == ownMmsi)
    }

    private fun isOwnObjectHidden(ais: net.osmand.shared.aistracker.AisObject): Boolean {
        return isOwnObject(ais) && (!plugin.aisDisplayOwnPosition.get())
    }

    fun drawGuardZoneRing(canvas: Canvas, tileBox: RotatedTileBox) {
        val ownLoc = plugin.application.locationProvider.lastKnownLocation ?: return
        val radiusNm = plugin.aisGuardZoneRadius.get().toDouble().coerceIn(0.25, 10.0)
        val radiusM = radiusNm * 1852.0

        val cx = tileBox.getPixXFromLatLon(ownLoc.latitude, ownLoc.longitude)
        val cy = tileBox.getPixYFromLatLon(ownLoc.latitude, ownLoc.longitude)
        val northP = net.osmand.shared.util.KMapUtils.rhumbDestinationPoint(ownLoc.latitude, ownLoc.longitude, radiusM, 0.0)
        val northY = tileBox.getPixYFromLatLon(northP.latitude, northP.longitude)
        val pixRadius = kotlin.math.abs(cy - northY).coerceAtLeast(10f)

        val isNight = NauticalPlugin.isNightVision(plugin.application)
        val aisObjects = plugin.aisManager?.getAisObjects() ?: emptyList()

        var hasIntrusion = false
        for (ais in aisObjects) {
            if (isOwnObject(ais) || isOwnObjectHidden(ais)) continue
            val pos = ais.position ?: continue
            val dist = net.osmand.util.MapUtils.getDistance(ownLoc.latitude, ownLoc.longitude, pos.latitude, pos.longitude)
            if (dist <= radiusM) {
                hasIntrusion = true
                break
            }
        }

        if (isNight) {
            guardZonePaint.color = 0x80B71C1C.toInt()
            guardZoneFillPaint.color = if (hasIntrusion) 0x25FF1744.toInt() else 0x10FF1744.toInt()
            guardZoneAlertPaint.color = 0xFFFF1744.toInt()
        } else {
            guardZonePaint.color = 0xFFFFA000.toInt()
            guardZoneFillPaint.color = if (hasIntrusion) 0x20FF1744.toInt() else 0x12FFA000.toInt()
            guardZoneAlertPaint.color = 0xFFFF1744.toInt()
        }

        canvas.drawCircle(cx, cy, pixRadius, guardZoneFillPaint)

        if (hasIntrusion) {
            val pulse = (kotlin.math.sin((System.currentTimeMillis() % 1000L) / 1000.0 * Math.PI * 2.0) * 0.5 + 0.5).toFloat()
            guardZoneAlertPaint.alpha = ((0.5f + 0.5f * pulse) * 255).toInt()
            canvas.drawCircle(cx, cy, pixRadius, guardZoneAlertPaint)
        } else {
            canvas.drawCircle(cx, cy, pixRadius, guardZonePaint)
        }
    }

    fun drawCollisionWedges(canvas: Canvas, tileBox: RotatedTileBox) {
        val ownLoc = plugin.application.locationProvider.lastKnownLocation ?: return
        val ownSpeedMps = (ownLoc.speed.toDouble()).coerceAtLeast(1.0)
        val ownLat = ownLoc.latitude
        val ownLon = ownLoc.longitude

        val manager = plugin.aisManager ?: return
        val aisObjects = manager.getAisObjects()
        if (aisObjects.isEmpty()) return

        val isNight = NauticalPlugin.isNightVision(plugin.application)
        val density = plugin.application.resources.displayMetrics.density
        val cx = tileBox.getPixXFromLatLon(ownLat, ownLon)
        val cy = tileBox.getPixYFromLatLon(ownLat, ownLon)
        val radius = 55f * density

        val safeCpaM = plugin.aisCpaWarningDistance.get().toDouble().coerceIn(0.1, 5.0) * 1852.0

        collisionWedgePaint.color = if (isNight) 0x40FF1744.toInt() else 0x35FF1744.toInt()
        collisionWedgeStrokePaint.color = 0xFFFF1744.toInt()
        evasionArcPaint.color = if (isNight) 0x8080FF8A.toInt() else 0x9000E676.toInt()

        collisionWedgeRect.set(cx - radius, cy - radius, cx + radius, cy + radius)

        // One wedge per dangerous target (EB14-05): the loop previously
        // `break`-ed after the first computed band, so with several fast
        // closing contacts the overlay silently hid all but one. The green
        // evasion arc describes the safe remainder of the ring for ONE
        // threat, so it is only drawn in the single-threat case; with
        // multiple wedges it would falsely bless a heading that another
        // target's wedge covers.
        val bands = mutableListOf<Pair<Double, Double>>()
        for (ais in aisObjects) {
            if (isOwnObject(ais) || isOwnObjectHidden(ais)) continue
            val pos = ais.position ?: continue
            val dist = net.osmand.util.MapUtils.getDistance(ownLat, ownLon, pos.latitude, pos.longitude)
            if (dist > 6.0 * 1852.0) continue // Only evaluate targets within 6 NM

            val cogDeg = ais.cog ?: continue
            val sogKn = ais.sog ?: continue
            if (sogKn < 0.5) continue
            val sogMps = sogKn * 0.514444

            val targetBearing = (net.osmand.shared.util.KMapUtils.getBearing(ownLat, ownLon, pos.latitude, pos.longitude).toDegrees() + 360.0) % 360.0

            val band = AisCollisionWedgeGeometry.computeSafeHeadingBand(
                ownSpeedMps, sogMps, cogDeg, targetBearing, dist, safeCpaM
            )
            if (band != null) {
                bands.add(band)
            }
        }

        for (band in bands) {
            val sweep = (band.second - band.first).toFloat().coerceAtLeast(6f)
            val startAngle = (band.first - 90.0 - tileBox.rotate).toFloat()

            collisionWedgePath.rewind()
            collisionWedgePath.moveTo(cx, cy)
            collisionWedgePath.arcTo(collisionWedgeRect, startAngle, sweep)
            collisionWedgePath.close()

            canvas.drawPath(collisionWedgePath, collisionWedgePaint)
            canvas.drawArc(collisionWedgeRect, startAngle, sweep, false, collisionWedgeStrokePaint)
        }

        if (bands.size == 1) {
            val band = bands.first()
            val sweep = (band.second - band.first).toFloat().coerceAtLeast(6f)
            val startAngle = (band.first - 90.0 - tileBox.rotate).toFloat()
            canvas.drawArc(collisionWedgeRect, startAngle + sweep, 360f - sweep, false, evasionArcPaint)
        }
    }
}
