package net.osmand.plus.plugins.nautical.radar.ui

import androidx.core.content.ContextCompat
import net.osmand.plus.R
import android.content.Context
import android.graphics.*
import android.graphics.PointF
import android.view.MotionEvent
import net.osmand.data.RotatedTileBox
import net.osmand.plus.OsmandApplication
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.views.layers.base.OsmandMapLayer
import net.osmand.plus.views.OsmandMapTileView

class RadarMapLayer(
    private val context: Context
) : OsmandMapLayer(context) {

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = ContextCompat.getColor(context, R.color.nautical_race_cyan_dim_80)
    }

    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = ContextCompat.getColor(context, R.color.nautical_race_cyan_dim_40)
    }

    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val chipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.nautical_day_chip_bg)
    }

    private val chipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = ContextCompat.getColor(context, R.color.nautical_race_cyan)
    }

    private val chipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 24f
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val chipRect = RectF()
    private val sweepSweepShaderMatrix = Matrix()

    override fun drawInScreenPixels(): Boolean = true

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        val app = context.applicationContext as? OsmandApplication ?: return
        val isNight = NauticalPlugin.isNightVision(app)
        val opacity = app.settings.NAUTICAL_RADAR_OPACITY.get().coerceIn(20, 100) / 100f
        val gain = app.settings.NAUTICAL_RADAR_GAIN.get()
        val seaClutter = app.settings.NAUTICAL_RADAR_SEA_CLUTTER.get()

        val loc = app.locationProvider.lastKnownLocation ?: return
        val cx = tileBox.getPixXFromLatLon(loc.latitude, loc.longitude)
        val cy = tileBox.getPixYFromLatLon(loc.latitude, loc.longitude)

        // Range rings (0.5 NM, 1.0 NM, 2.0 NM in pixels)
        val nmToMeters = 1852.0
        val ringsNm = floatArrayOf(0.5f, 1.0f, 2.0f)

        ringPaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_60) else ContextCompat.getColor(context, R.color.nautical_race_cyan_dim_60)
        spokePaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_30) else ContextCompat.getColor(context, R.color.nautical_race_cyan_dim_30)
        ringPaint.alpha = (ringPaint.alpha * opacity).toInt()
        spokePaint.alpha = (spokePaint.alpha * opacity).toInt()

        // Screen density is not a map scale: convert ring radii from meters to
        // pixels via the tile box so rings track zoom (same idiom as
        // NauticalMapLayer.getPixelsPerMeter).
        val pixelsPerMeter = getPixelsPerMeter(tileBox, loc.latitude, loc.longitude)

        for (nm in ringsNm) {
            val radiusPx = (nm * nmToMeters * pixelsPerMeter).toFloat().coerceAtLeast(10f)
            canvas.drawCircle(cx, cy, radiusPx, ringPaint)
        }

        // Draw crosshair spokes
        val maxRadius = (2.0 * nmToMeters * pixelsPerMeter).toFloat().coerceAtLeast(20f)
        canvas.drawLine(cx - maxRadius, cy, cx + maxRadius, cy, spokePaint)
        canvas.drawLine(cx, cy - maxRadius, cx, cy + maxRadius, spokePaint)

        // Draw HUD Control Chip (top-left or clickable badge)
        val density = context.resources.displayMetrics.density
        val autoGain = app.settings.NAUTICAL_RADAR_AUTO_GAIN.get()
        val rainClutter = app.settings.NAUTICAL_RADAR_RAIN_CLUTTER.get()
        // E74 (the E39 deferred residual): the HUD chip label localizes
        // through the string resources (en + el); the auto-gain value reuses
        // the sheet's own mode token (locales without the radar family
        // translated fall back to the source value, the documented model).
        val gainText = if (autoGain) context.getString(R.string.nautical_radar_mode_auto) else "$gain%"
        val label = context.getString(R.string.nautical_radar_chip_label, gainText, seaClutter, rainClutter)
        chipTextPaint.textSize = 12f * density
        // E83 (the E39-recorded measureText residual): the chip width now
        // follows the measured label instead of the fixed 260 dp estimate
        // (EB15-06 had widened a guess for the RAIN segment), so the widest
        // locale can no longer overflow the chip and short labels waste no
        // space; 16 dp padding per side, floored at 120 dp so the tap target
        // stays comfortable.
        val chipW = (chipTextPaint.measureText(label) + 32f * density).coerceAtLeast(120f * density)
        val chipH = 36f * density
        val chipX = 16f * density
        val chipY = 80f * density

        chipRect.set(chipX, chipY, chipX + chipW, chipY + chipH)

        chipBgPaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_bg) else ContextCompat.getColor(context, R.color.nautical_day_chip_bg)
        chipStrokePaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_race_cyan)
        chipTextPaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_data) else ContextCompat.getColor(context, R.color.nautical_map_text)

        canvas.drawRoundRect(chipRect, 8f * density, 8f * density, chipBgPaint)
        canvas.drawRoundRect(chipRect, 8f * density, 8f * density, chipStrokePaint)

        canvas.drawText(label, chipRect.centerX(), chipRect.centerY() + (chipTextPaint.textSize * 0.35f), chipTextPaint)
    }

    override fun onSingleTap(point: PointF, tileBox: RotatedTileBox): Boolean {
        if (chipRect.contains(point.x, point.y)) {
            val mapActivity = context as? MapActivity
            if (mapActivity != null && !mapActivity.isFinishing && !mapActivity.isDestroyed) {
                RadarControlBottomSheet.show(mapActivity.supportFragmentManager)
                return true
            }
        }
        return false
    }

    private fun getPixelsPerMeter(tileBox: RotatedTileBox, lat: Double, lon: Double): Float {
        val px = tileBox.getPixXFromLatLon(lat, lon)
        val py = tileBox.getPixYFromLatLon(lat, lon)
        val latStep = 0.0001
        val p2x = tileBox.getPixXFromLatLon(lat + latStep, lon)
        val p2y = tileBox.getPixYFromLatLon(lat + latStep, lon)
        val pxDist = kotlin.math.hypot((p2x - px).toDouble(), (p2y - py).toDouble())
        val meterDist = net.osmand.util.MapUtils.getDistance(lat, lon, lat + latStep, lon)
        return if (meterDist > 0) (pxDist / meterDist).toFloat() else 0f
    }
}
