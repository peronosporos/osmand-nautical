package net.osmand.plus.plugins.nautical

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import androidx.core.content.ContextCompat
import net.osmand.data.RotatedTileBox
import net.osmand.plus.R
import kotlin.math.*

internal class NauticalMapStatusIndicators(
    private val host: NauticalMapLayer,
    private val context: Context
) {

    private val drPaint get() = host.drPaint
    private val textPaint get() = host.textPaint
    private val warningPaint get() = host.warningPaint
    private val warningBgPaint get() = host.warningBgPaint

    fun drawAmbientMap(canvas: Canvas, tileBox: RotatedTileBox, engine: net.osmand.plus.plugins.nautical.engine.SignalKEngine, density: Float) {
        // High-contrast, low-bit drawing for Wear OS Ambient Mode
        val state = engine.getCurrentState()
        val lat = state.latitude ?: return
        val lon = state.longitude ?: return
        val startX = tileBox.getPixXFromLatLon(lat, lon)
        val startY = tileBox.getPixYFromLatLon(lat, lon)

        // Deliberate pure white on the black Wear OS ambient (OLED) screen;
        // not themed so the low-bit ambient rendering stays maximally readable.
        val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }

        // Draw boat as a simple triangle
        val boatPath = Path()
        val boatSize = 15f * density
        val hdg = state.headingTrue ?: 0.0
        boatPath.moveTo(startX + boatSize * sin(hdg).toFloat(), startY - boatSize * cos(hdg).toFloat())
        boatPath.lineTo(startX + boatSize * sin(hdg + 2.3).toFloat(), startY - boatSize * cos(hdg + 2.3).toFloat())
        boatPath.lineTo(startX + boatSize * sin(hdg - 2.3).toFloat(), startY - boatSize * cos(hdg - 2.3).toFloat())
        boatPath.close()
        canvas.drawPath(boatPath, ambientPaint)

        // Only draw COG vector if sog > 0.5
        if ((state.speedOverGround ?: 0.0) > 0.5) {
            val cog = state.courseOverGroundTrue ?: 0.0
            val endX = startX + 40f * density * sin(cog).toFloat()
            val endY = startY - 40f * density * cos(cog).toFloat()
            canvas.drawLine(startX, startY, endX, endY, ambientPaint)
        }
    }

    fun drawDrIndicator(canvas: Canvas, x: Float, y: Float, isSunlight: Boolean) {
        val density = context.resources.displayMetrics.density
        drPaint.color = if (isSunlight) Color.BLACK else ContextCompat.getColor(context, R.color.nautical_map_dr)
        drPaint.strokeWidth = 3f * density
        // Scale the dash with the stroke; ambient redraws are infrequent so the
        // small allocation is acceptable here.
        drPaint.pathEffect = DashPathEffect(floatArrayOf(15f * density, 10f * density), 0f)
        
        // Industry Standard DR Symbol: Circle around position with cross
        canvas.drawCircle(x, y, 40f * density, drPaint)
        
        val crossSize = 10f * density
        canvas.drawLine(x - crossSize, y, x + crossSize, y, drPaint)
        canvas.drawLine(x, y - crossSize, x, y + crossSize, drPaint)
        
        // Label with shadow for high contrast
        val oldColor = textPaint.color
        val oldSize = textPaint.textSize
        textPaint.color = drPaint.color
        textPaint.textSize = 14f * density
        canvas.drawText(context.getString(R.string.nautical_dr_badge), x, y + 60f * density, textPaint)
        textPaint.color = oldColor
        textPaint.textSize = oldSize
    }

    fun drawConnectionWarning(canvas: Canvas) {
        val now = System.currentTimeMillis()
        if (((now / 500) % 2) == 0L) return // Blink 1Hz
        
        val density = context.resources.displayMetrics.density
        val text = context.getString(R.string.nautical_sk_connection_lost)
        val x = canvas.width / 2f
        val y = 200f * density // Top area

        val oldColor = warningPaint.color
        val oldSize = warningPaint.textSize
        val oldFakeBold = warningPaint.isFakeBoldText

        warningPaint.color = ContextCompat.getColor(context, R.color.nautical_map_alert_text)
        warningPaint.textSize = 70f * density
        warningPaint.isFakeBoldText = true

        // Measure with the size actually drawn, so the banner box fits on every density.
        val textWidth = warningPaint.measureText(text)
        val padding = 20f * density
        canvas.drawRect((x - (textWidth / 2)) - padding, y - 80f * density, x + (textWidth / 2) + padding, y + 30f * density, warningBgPaint)

        canvas.drawText(text, x, y, warningPaint)
        
        warningPaint.color = oldColor
        warningPaint.textSize = oldSize
        warningPaint.isFakeBoldText = oldFakeBold
    }
}
