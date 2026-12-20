package net.osmand.plus.plugins.nautical.map.layers

import androidx.core.content.ContextCompat
import net.osmand.plus.R
import android.content.Context
import android.graphics.*
import kotlinx.coroutines.*
import net.osmand.data.RotatedTileBox
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.grib.repository.GribRepository
import net.osmand.plus.plugins.nautical.grib.repository.GribStatus
import net.osmand.shared.settings.enums.MetricsConstants
import net.osmand.plus.plugins.nautical.grib.parser.GribInterpolationEngine
import net.osmand.plus.views.layers.base.OsmandMapLayer
import java.util.*
import kotlin.math.*
import androidx.core.graphics.withTranslation

/**
 * Custom OsmAnd map layer for oceanographic GRIB data: 
 * Surface Pressure Isobars, Wave Height/Direction vectors, and Tidal/Ocean Current vectors.
 *
 * Since E69 an opt-in wind-speed heatmap surface joins the E64 SST
 * surface (the same lattice / rotation / toggle machinery).
 */
class OceanographicGribMapLayer(context: Context) : OsmandMapLayer(context) {

    private companion object {
        /** E64: the heatmap cell fill alpha (the base map stays visible beneath). */
        const val SST_HEATMAP_ALPHA = 120

        /** E69: the wind heatmap cell fill alpha (same visibility contract). */
        const val WIND_HEATMAP_ALPHA = 120
    }

    private val isobarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_day_gray) // Dark gray for isobars
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val troughPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_day_coral) // Accent highlight for steep pressure gradients / troughs
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_day_blue) // Blue for wave vectors
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val currentVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val currentArrowHeadPath = Path()
    private val currentLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 20f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        style = Paint.Style.FILL
    }
    private val currentLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
        alpha = 200
        style = Paint.Style.FILL
    }
    private val currentLabelRect = RectF()

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_day_gray_dark)
        textSize = 24f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        style = Paint.Style.FILL
    }

    private val warningPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_icon_alert)
        textSize = 40f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        style = Paint.Style.FILL
    }

    private val warningBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_day_yellow)
        alpha = 200
        style = Paint.Style.FILL
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
        alpha = 180
        style = Paint.Style.FILL
    }

    // E63: the conditions labels (sea/air temperature, precipitation) and
    // their backing chips.
    private val conditionsLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 18f
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        style = Paint.Style.FILL
    }
    private val conditionsLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
        alpha = 170
        style = Paint.Style.FILL
    }
    private val conditionsLabelRect = RectF()

    // E64: the SST heatmap cell fill (per-cell color; the night-vision
    // filter rides on the colorFilter set in applyThemePaints).
    private val sstHeatmapPaint = Paint().apply {
        style = Paint.Style.FILL
        alpha = SST_HEATMAP_ALPHA
    }
    private val sstCellRect = RectF()

    // E69: the wind-speed heatmap cell fill (per-cell color; the night
    // filter rides on the colorFilter set in applyThemePaints).
    private val windHeatmapPaint = Paint().apply {
        style = Paint.Style.FILL
        alpha = WIND_HEATMAP_ALPHA
    }
    private val windCellRect = RectF()

    private val labelRect = RectF()

    private data class WaveVector(
        val lat: Double,
        val lon: Double,
        val length: Float,
        // EB1-13 (approved): null when the file carries no direction field -
        // height-only points render as dots, not arrows.
        val rotation: Float?,
        val label: String?
    )

    private data class IsobarLabel(
        val lat: Double,
        val lon: Double,
        val text: String
    )

    // E63: one sparse conditions label per grid point (sea temperature
    // priority, air temperature where the file has no sea temperature,
    // precipitation rate appended when >= 0.2 mm/h), with the resolved
    // color so day/night palettes pick correctly at prepare time.
    private data class ConditionLabel(
        val lat: Double,
        val lon: Double,
        val text: String,
        val color: Int
    )

    // E64: one heatmap lattice cell - the southwest corner plus the cell
    // size in degrees and the ramp-resolved fill color.
    private data class SstCell(
        val lat: Double,
        val lon: Double,
        val sizeDeg: Double,
        val color: Int
    )

    // E69: one wind-heatmap lattice cell, the same shape as SstCell.
    private data class WindCell(
        val lat: Double,
        val lon: Double,
        val sizeDeg: Double,
        val color: Int
    )

    private data class GribRenderCache(
        val isobarLatLons: List<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>> = emptyList(),
        val troughLatLons: List<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>> = emptyList(),
        val isobarLabels: List<IsobarLabel> = emptyList(),
        val waveVectors: List<WaveVector> = emptyList(),
        val zoom: Int = -1,
        val centerLat: Double = 0.0,
        val centerLon: Double = 0.0,
        val timestamp: Long = 0,
        val isExpired: Boolean = false,
        // E63: the sparse sea/air temperature and precipitation labels.
        val conditionLabels: List<ConditionLabel> = emptyList(),
        // E64: the sea-temperature heatmap lattice (empty when the toggle
        // is off or the file carries no sea temperature).
        val sstCells: List<SstCell> = emptyList(),
        // E69: the wind-speed heatmap lattice (empty when the toggle is
        // off or the file carries no wind fields).
        val windCells: List<WindCell> = emptyList()
    )

    private var isobarLinesBuffer = FloatArray(2048)
    private var troughLinesBuffer = FloatArray(2048)
    private var waveLinesBuffer = FloatArray(2048)

    var selectedTimestamp: Long? = null
        set(value) {
            if (field != value) {
                field = value
                renderCache = GribRenderCache() // Invalidate cache for new timestamp
                val app = context.applicationContext as OsmandApplication
                app.osmandMap?.refreshMap()
            }
        }

    @Volatile
    private var renderCache = GribRenderCache()
    private val layerScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var updateJob: Job? = null

    /** Drop the cached render so the next draw rebuilds. Public so settings UI
     * (layer chips) can force an immediate rebuild after toggling layer prefs. */
    fun invalidateRenderCache() {
        renderCache = GribRenderCache()
    }

    override fun drawInScreenPixels(): Boolean = true

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        if (tileBox.zoom < 3) return // Lowered zoom limit for overview

        val app = context.applicationContext as OsmandApplication
        // The display toggle gates rendering; module enablement gates layer
        // registration (NauticalLayerManager) and data acquisition.
        if (!app.settings.NAUTICAL_SHOW_GRIB_OVERLAY.get()) return
        val isNight = NauticalPlugin.isNightVision(app)
        applyThemePaints(isNight)

        val repository = SailingDependencyContainer.gribRepository
        if (repository?.status?.value != GribStatus.READY) {
            if (app.settings.NAUTICAL_SHOW_GRIB_CURRENTS.get()) {
                drawCurrentVectors(canvas, tileBox, null, isNight)
            }
            return
        }

        val timestamp = selectedTimestamp ?: System.currentTimeMillis()
        val center = tileBox.centerLatLon
        
        // Improved pan-debounce for GRIB refresh
        val moveThreshold = if (tileBox.zoom > 12) 0.002 else 0.01 // Finer threshold
        if (renderCache.zoom != tileBox.zoom || 
            abs(renderCache.centerLat - center.latitude) > moveThreshold || 
            abs(renderCache.centerLon - center.longitude) > moveThreshold ||
            abs(renderCache.timestamp - timestamp) > (if (selectedTimestamp != null) 0 else 300000)) {
            
            if (app.settings.NAUTICAL_GRIB_SOURCE_SIGNALK.get() && repository.status.value == GribStatus.IDLE) {
                val pluginId = app.settings.NAUTICAL_GRIB_SIGNALK_PLUGIN_ID.get()
                NauticalPlugin.engine?.getRestService()?.let { service ->
                    repository.fetchFromSignalK(service, pluginId)
                }
            }
            triggerCacheUpdate(tileBox, repository, timestamp)
        }

        val cache = renderCache
        
        // 0. (E64) the SST heatmap surface, under everything else GRIB
        // draws. The raster-charts rotation pattern (E59): the canvas is
        // pre-rotated by the map rotation and the cells anchor through the
        // NoRot pixel accessors, so the surface rotates with the map.
        if (cache.sstCells.isNotEmpty()) {
            val mapRotate = tileBox.rotate
            if (mapRotate != 0f) {
                canvas.save()
                canvas.rotate(mapRotate, tileBox.centerPixelX.toFloat(), tileBox.centerPixelY.toFloat())
            }
            for (cell in cache.sstCells) {
                val left = tileBox.getPixXFromLonNoRot(cell.lon).toFloat()
                val top = tileBox.getPixYFromLatNoRot(cell.lat + cell.sizeDeg).toFloat()
                val right = tileBox.getPixXFromLonNoRot(cell.lon + cell.sizeDeg).toFloat()
                val bottom = tileBox.getPixYFromLatNoRot(cell.lat).toFloat()
                sstHeatmapPaint.color = cell.color
                // Half a pixel of overlap per side so adjacent cells never
                // leave hairline gaps at fractional zooms.
                sstCellRect.set(left - 0.5f, top - 0.5f, right + 0.5f, bottom + 0.5f)
                canvas.drawRect(sstCellRect, sstHeatmapPaint)
            }
            if (mapRotate != 0f) {
                canvas.restore()
            }
        }

        // 0.5 (E69) the wind-speed heatmap surface, above the SST surface
        // and under every other GRIB item; the same E59 rotation pattern.
        // Both surfaces on = stacked translucency (documented honestly).
        if (cache.windCells.isNotEmpty()) {
            val mapRotate = tileBox.rotate
            if (mapRotate != 0f) {
                canvas.save()
                canvas.rotate(mapRotate, tileBox.centerPixelX.toFloat(), tileBox.centerPixelY.toFloat())
            }
            for (cell in cache.windCells) {
                val left = tileBox.getPixXFromLonNoRot(cell.lon).toFloat()
                val top = tileBox.getPixYFromLatNoRot(cell.lat + cell.sizeDeg).toFloat()
                val right = tileBox.getPixXFromLonNoRot(cell.lon + cell.sizeDeg).toFloat()
                val bottom = tileBox.getPixYFromLatNoRot(cell.lat).toFloat()
                windHeatmapPaint.color = cell.color
                windCellRect.set(left - 0.5f, top - 0.5f, right + 0.5f, bottom + 0.5f)
                canvas.drawRect(windCellRect, windHeatmapPaint)
            }
            if (mapRotate != 0f) {
                canvas.restore()
            }
        }

        // 1. Accent highlights along steep pressure gradient troughs
        if (cache.troughLatLons.isNotEmpty()) {
            val neededSize = cache.troughLatLons.size * 4
            if (troughLinesBuffer.size < neededSize) {
                troughLinesBuffer = FloatArray(neededSize)
            }
            for (i in cache.troughLatLons.indices) {
                val pair = cache.troughLatLons[i]
                troughLinesBuffer[i * 4] = tileBox.getPixXFromLatLon(pair.first.latitude, pair.first.longitude)
                troughLinesBuffer[i * 4 + 1] = tileBox.getPixYFromLatLon(pair.first.latitude, pair.first.longitude)
                troughLinesBuffer[i * 4 + 2] = tileBox.getPixXFromLatLon(pair.second.latitude, pair.second.longitude)
                troughLinesBuffer[i * 4 + 3] = tileBox.getPixYFromLatLon(pair.second.latitude, pair.second.longitude)
            }
            canvas.drawLines(troughLinesBuffer, 0, neededSize, troughPaint)
        }

        // 2. Optimized isobar rendering with preallocated buffer (zero onDraw allocations)
        if (cache.isobarLatLons.isNotEmpty()) {
            val neededSize = cache.isobarLatLons.size * 4
            if (isobarLinesBuffer.size < neededSize) {
                isobarLinesBuffer = FloatArray(neededSize)
            }
            for (i in cache.isobarLatLons.indices) {
                val pair = cache.isobarLatLons[i]
                isobarLinesBuffer[i * 4] = tileBox.getPixXFromLatLon(pair.first.latitude, pair.first.longitude)
                isobarLinesBuffer[i * 4 + 1] = tileBox.getPixYFromLatLon(pair.first.latitude, pair.first.longitude)
                isobarLinesBuffer[i * 4 + 2] = tileBox.getPixXFromLatLon(pair.second.latitude, pair.second.longitude)
                isobarLinesBuffer[i * 4 + 3] = tileBox.getPixYFromLatLon(pair.second.latitude, pair.second.longitude)
            }
            canvas.drawLines(isobarLinesBuffer, 0, neededSize, isobarPaint)
        }

        val textHeight = labelPaint.textSize
        for (label in cache.isobarLabels) {
            val px = tileBox.getPixXFromLatLon(label.lat, label.lon)
            val py = tileBox.getPixYFromLatLon(label.lat, label.lon)
            
            val textWidth = labelPaint.measureText(label.text)
            labelRect.set(px - textWidth / 2 - 4, py - textHeight / 2 - 4, px + textWidth / 2 + 4, py + textHeight / 2 + 4)
            canvas.drawRect(labelRect, labelBgPaint)
            canvas.drawText(label.text, px, py + textHeight / 3, labelPaint)
        }

        // 3. Render Wave Vectors (Batched)
        drawWaveVectorsBatched(canvas, cache.waveVectors, tileBox, isNight)

        // 3.5 (E63): the sparse conditions labels
        for (label in cache.conditionLabels) {
            val px = tileBox.getPixXFromLatLon(label.lat, label.lon)
            val py = tileBox.getPixYFromLatLon(label.lat, label.lon)
            val textWidth = conditionsLabelPaint.measureText(label.text)
            val textHeight = conditionsLabelPaint.textSize
            conditionsLabelRect.set(px - textWidth / 2 - 3, py - textHeight - 3, px + textWidth / 2 + 3, py + 3)
            canvas.drawRect(conditionsLabelRect, conditionsLabelBgPaint)
            conditionsLabelPaint.color = label.color
            canvas.drawText(label.text, px, py - 4f, conditionsLabelPaint)
        }

        // 4. Render Ocean/Tidal Current Vectors
        drawCurrentVectors(canvas, tileBox, repository.engine, isNight)

        // 5. Render "EXPIRED FORECAST" Banner (Adjusted position, only if live and expired)
        if (cache.isExpired && selectedTimestamp == null) {
            drawExpiredBanner(canvas, isNight)
        }
    }

    private fun applyThemePaints(isNight: Boolean) {
        if (isNight) {
            isobarPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_stroke) // Deep monochromatic red for isobars
            troughPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_primary) // High-contrast red accent for steep pressure gradients
            troughPaint.alpha = 200
            labelPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_data) // Data readout token
            labelBgPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_bg) // Translucent deep red/black
            wavePaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_primary)
            currentLabelBgPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_bg)
            warningBgPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_bg)
            warningPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_primary)
            conditionsLabelBgPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_bg)
            sstHeatmapPaint.colorFilter = NauticalPlugin.NIGHT_VISION_FILTER
            windHeatmapPaint.colorFilter = NauticalPlugin.NIGHT_VISION_FILTER
        } else {
            isobarPaint.color = ContextCompat.getColor(context, R.color.nautical_day_gray) // Dark gray for isobars
            troughPaint.color = ContextCompat.getColor(context, R.color.nautical_day_coral) // Coral/amber accent for steep pressure gradients
            troughPaint.alpha = 180
            labelPaint.color = ContextCompat.getColor(context, R.color.nautical_day_gray_dark)
            labelBgPaint.color = ContextCompat.getColor(context, R.color.nautical_map_text)
            labelBgPaint.alpha = 180
            wavePaint.color = ContextCompat.getColor(context, R.color.nautical_day_blue)
            currentLabelBgPaint.color = ContextCompat.getColor(context, R.color.nautical_map_text)
            currentLabelBgPaint.alpha = 200
            warningBgPaint.color = ContextCompat.getColor(context, R.color.nautical_day_yellow)
            warningBgPaint.alpha = 200
            warningPaint.color = ContextCompat.getColor(context, R.color.nautical_map_icon_alert)
            conditionsLabelBgPaint.color = ContextCompat.getColor(context, R.color.nautical_map_text)
            conditionsLabelBgPaint.alpha = 170
            sstHeatmapPaint.colorFilter = null
            windHeatmapPaint.colorFilter = null
        }
    }

    fun drawCurrentVectors(canvas: Canvas, tileBox: RotatedTileBox, gribEngine: GribInterpolationEngine?, isNight: Boolean = false) {
        val app = context.applicationContext as OsmandApplication
        if (!app.settings.NAUTICAL_SHOW_GRIB_CURRENTS.get()) return

        val stepPx = (64f * tileBox.density).coerceAtLeast(32f)
        val pixWidth = tileBox.pixWidth.toFloat()
        val pixHeight = tileBox.pixHeight.toFloat()
        val timestamp = System.currentTimeMillis()
        val mapRotate = tileBox.rotate

        val liveState = NauticalPlugin.engine?.getCurrentState()
        val hasLiveDrift = liveState?.latitude != null && liveState.longitude != null &&
                liveState.drift != null && liveState.setTrue != null

        var py = stepPx / 2f
        while (py < pixHeight) {
            var px = stepPx / 2f
            while (px < pixWidth) {
                val lat = tileBox.getLatFromPixel(px, py)
                val lon = tileBox.getLonFromPixel(px, py)

                var u: Double? = null
                var v: Double? = null

                val gribVector = gribEngine?.getCurrentVector(lat, lon, timestamp)
                if (gribVector != null) {
                    u = gribVector.u
                    v = gribVector.v
                } else if (hasLiveDrift && liveState != null) {
                    val vesselLat = liveState.latitude ?: 0.0
                    val vesselLon = liveState.longitude ?: 0.0
                    val vesselPx = tileBox.getPixXFromLatLon(vesselLat, vesselLon)
                    val vesselPy = tileBox.getPixYFromLatLon(vesselLat, vesselLon)
                    val distPix = hypot((px - vesselPx).toDouble(), (py - vesselPy).toDouble())
                    if (distPix <= stepPx * 1.5) {
                        val driftMps = liveState.drift ?: 0.0
                        val setRad = liveState.setTrue ?: 0.0
                        u = driftMps * sin(setRad)
                        v = driftMps * cos(setRad)
                    }
                }

                if (u != null && v != null) {
                    val speedMps = sqrt(u * u + v * v)
                    val speedKn = speedMps * 1.943844

                    if (speedKn >= 0.15) {
                        val thetaRad = atan2(u, v)
                        val screenAngle = thetaRad - Math.toRadians(mapRotate.toDouble())

                        val color = if (isNight) {
                            when {
                                speedKn < 1.0 -> ContextCompat.getColor(context, R.color.nautical_night_vision_recording_idle) // Dark red
                                speedKn <= 2.5 -> ContextCompat.getColor(context, R.color.nautical_night_vision_recording) // Crimson red
                                else -> ContextCompat.getColor(context, R.color.nautical_night_vision_secondary) // Bright red
                            }
                        } else {
                            when {
                                speedKn < 1.0 -> ContextCompat.getColor(context, R.color.nautical_day_blue_deep) // Cyan/Blue
                                speedKn <= 2.5 -> ContextCompat.getColor(context, R.color.nautical_day_orange) // Amber
                                else -> ContextCompat.getColor(context, R.color.nautical_day_red_deep) // Red
                            }
                        }

                        currentVectorPaint.color = color
                        currentVectorPaint.strokeWidth = (if (speedKn > 2.5) 3.5f else 2.5f) * tileBox.density
                        currentVectorPaint.alpha = 230

                        val arrowLength = (speedKn * 16f * tileBox.density).toFloat().coerceIn(16f * tileBox.density, 54f * tileBox.density)
                        val dx = (sin(screenAngle) * arrowLength / 2f).toFloat()
                        val dy = (-cos(screenAngle) * arrowLength / 2f).toFloat()

                        val startX = px - dx
                        val startY = py - dy
                        val endX = px + dx
                        val endY = py + dy

                        // Shaft
                        canvas.drawLine(startX, startY, endX, endY, currentVectorPaint)

                        // Arrowhead
                        val headSize = (arrowLength * 0.35f).coerceIn(6f * tileBox.density, 16f * tileBox.density)
                        val leftHeadAngle = screenAngle + Math.toRadians(150.0)
                        val rightHeadAngle = screenAngle - Math.toRadians(150.0)

                        val leftHeadX = endX + (sin(leftHeadAngle) * headSize).toFloat()
                        val leftHeadY = endY - (cos(leftHeadAngle) * headSize).toFloat()
                        val rightHeadX = endX + (sin(rightHeadAngle) * headSize).toFloat()
                        val rightHeadY = endY - (cos(rightHeadAngle) * headSize).toFloat()

                        currentArrowHeadPath.reset()
                        currentArrowHeadPath.moveTo(endX, endY)
                        currentArrowHeadPath.lineTo(leftHeadX, leftHeadY)
                        currentArrowHeadPath.moveTo(endX, endY)
                        currentArrowHeadPath.lineTo(rightHeadX, rightHeadY)
                        canvas.drawPath(currentArrowHeadPath, currentVectorPaint)

                        // Speed label when zoom >= 13
                        if (tileBox.zoom >= 13) {
                            val labelText = context.getString(R.string.nautical_fmt_kn, speedKn)
                            val textWidth = currentLabelPaint.measureText(labelText)
                            val textHeight = currentLabelPaint.textSize
                            val labelX = endX + (sin(screenAngle) * 14f * tileBox.density).toFloat()
                            val labelY = endY - (cos(screenAngle) * 14f * tileBox.density).toFloat()

                            currentLabelRect.set(
                                labelX - textWidth / 2f - 4f,
                                labelY - textHeight / 2f - 2f,
                                labelX + textWidth / 2f + 4f,
                                labelY + textHeight / 2f + 2f
                            )
                            canvas.drawRoundRect(currentLabelRect, 4f, 4f, currentLabelBgPaint)
                            currentLabelPaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else color
                            canvas.drawText(labelText, labelX, labelY + textHeight * 0.35f, currentLabelPaint)
                        }
                    }
                }
                px += stepPx
            }
            py += stepPx
        }
    }

    private fun drawExpiredBanner(canvas: Canvas, isNight: Boolean = false) {
        val w = canvas.width.toFloat()
        val bannerHeight = 60f
        val top = 250f // Lowered to avoid top widgets
        canvas.drawRect(0f, top, w, top + bannerHeight, warningBgPaint)
        canvas.drawText("EXPIRED FORECAST", w / 2, top + bannerHeight * 0.75f, warningPaint)
    }

    private fun drawWaveVectorsBatched(canvas: Canvas, vectors: List<WaveVector>, tileBox: RotatedTileBox, isNight: Boolean = false) {
        if (vectors.isEmpty()) return
        val directionTo = (context.applicationContext as OsmandApplication).settings.NAUTICAL_GRIB_WAVE_DIRECTION_TO.get()
        val mapRotate = tileBox.rotate

        // EB1-13 (approved): only directed entries feed the batched line
        // buffer; height-only entries draw a dot of the same size scale.
        val neededSize = vectors.count { it.rotation != null } * 4
        if (neededSize > 0 && waveLinesBuffer.size < neededSize) {
            waveLinesBuffer = FloatArray(neededSize)
        }
        var lineIdx = 0
        for (i in vectors.indices) {
            val wv = vectors[i]
            val px = tileBox.getPixXFromLatLon(wv.lat, wv.lon)
            val py = tileBox.getPixYFromLatLon(wv.lat, wv.lon)

            val rot = wv.rotation
            if (rot == null) {
                // Height-only point: a filled dot (wavePaint is stroke-styled
                // for the arrows, so the fill style is applied for the circle
                // and restored), label centered above it.
                val oldStyle = wavePaint.style
                wavePaint.style = Paint.Style.FILL
                canvas.drawCircle(px, py, wv.length / 6f, wavePaint)
                wavePaint.style = oldStyle
                wv.label?.let {
                    canvas.drawText(it, px, py - wv.length / 6f - 6f, labelPaint)
                }
                continue
            }

            val finalRotation = Math.toRadians(((if (directionTo) rot else (rot + 180f)) - mapRotate).toDouble())
            val dx = (sin(finalRotation) * wv.length / 2).toFloat()
            val dy = (-cos(finalRotation) * wv.length / 2).toFloat()

            waveLinesBuffer[lineIdx * 4] = px - dx
            waveLinesBuffer[lineIdx * 4 + 1] = py - dy
            waveLinesBuffer[lineIdx * 4 + 2] = px + dx
            waveLinesBuffer[lineIdx * 4 + 3] = py + dy
            lineIdx++

            drawArrowHead(canvas, px + dx, py + dy, finalRotation.toFloat(), wv.length / 5)

            wv.label?.let {
                canvas.drawText(it, px + dx * 1.5f, py + dy * 1.5f + 10f, labelPaint)
            }
        }
        if (neededSize > 0) {
            canvas.drawLines(waveLinesBuffer, 0, neededSize, wavePaint)
        }
    }

    private fun drawArrowHead(canvas: Canvas, tipX: Float, tipY: Float, angleRad: Float, size: Float) {
        val angle1 = angleRad + Math.toRadians(150.0).toFloat()
        val angle2 = angleRad - Math.toRadians(150.0).toFloat()
        
        canvas.drawLine(tipX, tipY, tipX + sin(angle1) * size, tipY - cos(angle1) * size, wavePaint)
        canvas.drawLine(tipX, tipY, tipX + sin(angle2) * size, tipY - cos(angle2) * size, wavePaint)
    }

    private fun triggerCacheUpdate(tileBox: RotatedTileBox, repository: GribRepository, timestamp: Long) {
        updateJob?.cancel()
        updateJob = layerScope.launch {
            val app = context.applicationContext as OsmandApplication
            val osmandSettings = app.settings
            val center = tileBox.centerLatLon
            
            val newCache = withContext(Dispatchers.Default) {
                val isobarLatLons = mutableListOf<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>>()
                val troughLatLons = mutableListOf<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>>()
                val isobarLabels = mutableListOf<IsobarLabel>()
                val waveVectors = mutableListOf<WaveVector>()
                val conditionLabels = mutableListOf<ConditionLabel>()

                if (osmandSettings.NAUTICAL_SHOW_GRIB_PRESSURE.get()) {
                    prepareIsobars(tileBox, repository, timestamp, isobarLatLons, troughLatLons, isobarLabels, osmandSettings.NAUTICAL_GRIB_ISOBAR_STEP.get())
                }
                if (osmandSettings.NAUTICAL_SHOW_GRIB_WAVES.get()) {
                    prepareWaves(tileBox, repository, timestamp, waveVectors)
                }
                // E63: the conditions labels render only when the toggle (the
                // GRIB manager sheet's switch, default on) says so.
                val showConditions = osmandSettings.getCustomRenderProperty(
                    net.osmand.plus.plugins.nautical.grib.repository.GribRepository.GRIB_CONDITIONS_PROP, "true"
                ).get().toBoolean()
                if (showConditions) {
                    prepareConditions(tileBox, repository, timestamp, conditionLabels,
                        NauticalPlugin.isNightVision(app))
                }
                // E64: the SST heatmap (opt-in toggle; the surface paints
                // under every other GRIB item).
                val showSstHeatmap = osmandSettings.getCustomRenderProperty(
                    net.osmand.plus.plugins.nautical.grib.repository.GribRepository.SST_HEATMAP_PROP, "false"
                ).get().toBoolean()
                val sstCells = mutableListOf<SstCell>()
                if (showSstHeatmap) {
                    prepareSstHeatmap(tileBox, repository, timestamp, sstCells)
                }
                // E69: the wind-speed heatmap (opt-in toggle; painted above
                // the SST surface when both are on).
                val showWindHeatmap = osmandSettings.getCustomRenderProperty(
                    net.osmand.plus.plugins.nautical.grib.repository.GribRepository.WIND_HEATMAP_PROP, "false"
                ).get().toBoolean()
                val windCells = mutableListOf<WindCell>()
                if (showWindHeatmap) {
                    prepareWindHeatmap(tileBox, repository, timestamp, windCells)
                }

                val gridData = repository.gridData
                val latestTime = gridData?.timeSteps?.maxByOrNull { it.timestamp }?.timestamp ?: 0L
                val isExpired = latestTime > 0 && (timestamp - latestTime) > 86400000L

                GribRenderCache(isobarLatLons, troughLatLons, isobarLabels, waveVectors, tileBox.zoom, center.latitude, center.longitude, timestamp, isExpired, conditionLabels, sstCells, windCells)
            }
            renderCache = newCache
            app.osmandMap?.refreshMap()
        }
    }

    private fun prepareIsobars(
        tileBox: RotatedTileBox,
        repository: GribRepository,
        timestamp: Long,
        latLons: MutableList<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>>,
        troughLatLons: MutableList<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>>,
        labels: MutableList<IsobarLabel>,
        stepHpa: Int
    ) {
        val bounds = tileBox.latLonBounds
        val step = if (tileBox.zoom > 10) 0.25 else 0.5
        
        val minLat = (floor(min(bounds.top, bounds.bottom) / step) * step).coerceIn(-85.0, 85.0)
        val maxLat = (ceil(max(bounds.top, bounds.bottom) / step) * step).coerceIn(-85.0, 85.0)
        val minLon = floor(bounds.left / step) * step
        val maxLon = ceil(bounds.right / step) * step

        val gridLats = generateSequence(minLat) { it + step }.takeWhile { it <= maxLat }.toList()
        val gridLons = generateSequence(minLon) { it + step }.takeWhile { it <= maxLon }.toList()

        val nLat = gridLats.size
        val nLon = gridLons.size
        if (nLat < 2 || nLon < 2) return

        val pressureGrid = FloatArray(nLat * nLon)
        for (j in 0 until nLat) {
            for (i in 0 until nLon) {
                pressureGrid[j * nLon + i] = (repository.getPressure(gridLats[j], gridLons[i], timestamp) ?: Double.NaN).toFloat()
            }
        }

        // Steep gradient detection (>3 hPa per 60nm, i.e. > 0.05 hPa/nm)
        val gradientThreshold = 3.0 / 60.0 // 0.05 hPa/nm
        val steepCells = BooleanArray(nLat * nLon)

        for (j in 0 until nLat - 1) {
            val latRad = Math.toRadians(gridLats[j])
            val dxNm = (step * 60.0 * cos(latRad)).coerceAtLeast(1.0)
            val dyNm = step * 60.0

            for (i in 0 until nLon - 1) {
                val v00 = pressureGrid[j * nLon + i].toDouble()
                val v10 = pressureGrid[j * nLon + i + 1].toDouble()
                val v01 = pressureGrid[(j + 1) * nLon + i].toDouble()

                if (!v00.isNaN() && !v10.isNaN() && !v01.isNaN()) {
                    val dPdx = (v10 - v00) / dxNm
                    val dPdy = (v01 - v00) / dyNm
                    val gradMag = sqrt(dPdx * dPdx + dPdy * dPdy)
                    if (gradMag > gradientThreshold) {
                        steepCells[j * nLon + i] = true
                    }
                }
            }
        }

        val isobarLevels = (940..1060 step stepHpa).toList()
        
        for (level in isobarLevels) {
            val threshold = level.toDouble()
            var labelPlacedInView = false
            
            for (j in 0 until nLat - 1) {
                for (i in 0 until nLon - 1) {
                    val v00 = pressureGrid[j * nLon + i].toDouble()
                    val v10 = pressureGrid[j * nLon + i + 1].toDouble()
                    val v01 = pressureGrid[(j + 1) * nLon + i].toDouble()
                    val v11 = pressureGrid[(j + 1) * nLon + i + 1].toDouble()
                    
                    if (v00.isNaN() || v10.isNaN() || v01.isNaN() || v11.isNaN()) continue
                    
                    var case = 0
                    if (v00 >= threshold) case += 1
                    if (v10 >= threshold) case += 2
                    if (v11 >= threshold) case += 4
                    if (v01 >= threshold) case += 8
                    
                    val p00 = net.osmand.data.LatLon(gridLats[j], gridLons[i])
                    val p10 = net.osmand.data.LatLon(gridLats[j], gridLons[i+1])
                    val p11 = net.osmand.data.LatLon(gridLats[j+1], gridLons[i+1])
                    val p01 = net.osmand.data.LatLon(gridLats[j+1], gridLons[i])
                    
                    val segments = getSegmentsForCase(case, threshold, v00, v10, v11, v01, p00, p10, p11, p01)
                    latLons.addAll(segments)

                    if (steepCells[j * nLon + i]) {
                        troughLatLons.addAll(segments)
                    }
                    
                    if (!labelPlacedInView && segments.isNotEmpty() && (i % 8 == 0) && (j % 8 == 0)) {
                        val mid = segments[0].first
                        labels.add(IsobarLabel(mid.latitude, mid.longitude, getPressureLabel(threshold)))
                        labelPlacedInView = true
                    }
                }
            }
        }
    }

    private fun getSegmentsForCase(case: Int, t: Double, v00: Double, v10: Double, v11: Double, v01: Double, p00: net.osmand.data.LatLon, p10: net.osmand.data.LatLon, p11: net.osmand.data.LatLon, p01: net.osmand.data.LatLon): List<Pair<net.osmand.data.LatLon, net.osmand.data.LatLon>> {
        val bottom = interpolate(p00, p10, v00, v10, t)
        val right = interpolate(p10, p11, v10, v11, t)
        val top = interpolate(p01, p11, v01, v11, t)
        val left = interpolate(p00, p01, v00, v01, t)
        
        return when (case) {
            1, 14 -> listOf(Pair(bottom, left))
            2, 13 -> listOf(Pair(bottom, right))
            3, 12 -> listOf(Pair(left, right))
            4, 11 -> listOf(Pair(top, right))
            5 -> {
                val centerVal = (v00 + v10 + v11 + v01) / 4.0
                if (centerVal < t) listOf(Pair(bottom, right), Pair(top, left))
                else listOf(Pair(bottom, left), Pair(top, right))
            }
            6, 9 -> listOf(Pair(bottom, top))
            7, 8 -> listOf(Pair(left, top))
            10 -> {
                val centerVal = (v00 + v10 + v11 + v01) / 4.0
                if (centerVal < t) listOf(Pair(bottom, left), Pair(top, right))
                else listOf(Pair(bottom, right), Pair(top, left))
            }
            else -> emptyList()
        }
    }

    private fun interpolate(p1: net.osmand.data.LatLon, p2: net.osmand.data.LatLon, v1: Double, v2: Double, t: Double): net.osmand.data.LatLon {
        val fraction = (t - v1) / (v2 - v1)
        return net.osmand.data.LatLon(p1.latitude + fraction * (p2.latitude - p1.latitude), p1.longitude + fraction * (p2.longitude - p1.longitude))
    }

    private fun getPressureLabel(valHpa: Double): String {
        val app = context.applicationContext as OsmandApplication
        // Standard is hPa, but support inHg for US/UK
        val metrics = app.settings.METRIC_SYSTEM.get()
        return if (metrics == MetricsConstants.MILES_AND_FEET || metrics == MetricsConstants.MILES_AND_METERS || metrics == MetricsConstants.MILES_AND_YARDS) {
            String.format(Locale.US, "%.2f", valHpa * 0.02953)
        } else {
            "${valHpa.toInt()}"
        }
    }

    private fun getWaveLabel(valMeters: Double, periodSeconds: Double? = null): String {
        val app = context.applicationContext as OsmandApplication
        val metrics = app.settings.METRIC_SYSTEM.get()
        val heightPart = if (metrics.shouldUseFeet()) {
            String.format(Locale.US, "%.1f'", valMeters * 3.28084)
        } else {
            String.format(Locale.US, "%.1f m", valMeters)
        }
        // E63: the period suffix (seconds, unit-system independent).
        return if (periodSeconds != null && periodSeconds > 0) {
            heightPart + String.format(Locale.US, " / %.0fs", periodSeconds)
        } else heightPart
    }

    /**
     * E63: the sparse conditions-labels pass. SST (kelvin) has priority at a
     * shared grid point; air temperature renders where the file carries no
     * sea temperature; the precipitation rate (kg m-2 s-1 -> mm/h) appends
     * when >= 0.2 mm/h. Temperatures follow the metric system (degrees C,
     * degrees F under the imperial sets); precipitation stays mm/h. Colors
     * resolve here so the day/night palettes pick correctly.
     */
    private fun prepareConditions(
        tileBox: RotatedTileBox,
        repository: GribRepository,
        timestamp: Long,
        labels: MutableList<ConditionLabel>,
        isNight: Boolean
    ) {
        val bounds = tileBox.latLonBounds
        val step = when {
            tileBox.zoom > 11 -> 0.25
            tileBox.zoom > 8 -> 0.5
            else -> 1.0
        }
        val minLat = floor(min(bounds.top, bounds.bottom) / step) * step
        val maxLat = ceil(max(bounds.top, bounds.bottom) / step) * step
        val minLon = floor(bounds.left / step) * step
        val maxLon = ceil(bounds.right / step) * step

        val imperial = (context.applicationContext as OsmandApplication).settings.METRIC_SYSTEM.get().shouldUseFeet()
        val sstColor = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_data)
            else ContextCompat.getColor(context, R.color.nautical_day_blue)
        val airColor = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_data)
            else ContextCompat.getColor(context, R.color.nautical_day_gray_dark)

        for (lat in generateSequence(minLat) { it + step }.takeWhile { it <= maxLat }) {
            for (lon in generateSequence(minLon) { it + step }.takeWhile { it <= maxLon }) {
                val seaTempK = repository.getSeaTemp(lat, lon, timestamp)
                val airTempK = repository.getAirTemp(lat, lon, timestamp)
                val precipMmPerH = repository.getPrecipRate(lat, lon, timestamp)?.let { it * 3600.0 }

                var text: String? = null
                var color = sstColor
                when {
                    seaTempK != null -> {
                        text = formatTemp(seaTempK - 273.15, imperial)
                        color = sstColor
                    }
                    airTempK != null -> {
                        text = formatTemp(airTempK - 273.15, imperial)
                        color = airColor
                    }
                }
                if (precipMmPerH != null && precipMmPerH >= 0.2) {
                    text = (text?.let { it + " " } ?: "") + String.format(Locale.US, "%.1fmm/h", precipMmPerH)
                }
                if (text != null) {
                    labels.add(ConditionLabel(lat, lon, text!!, color))
                }
            }
        }
    }

    private fun formatTemp(tempC: Double, imperial: Boolean): String =
        if (imperial) String.format(Locale.US, "%.0f\u00b0F", tempC * 9.0 / 5.0 + 32.0)
        else String.format(Locale.US, "%.0f\u00b0C", tempC)

    /**
     * E64: the SST heatmap lattice. One interpolated sample at each cell's
     * CENTER (the repository query already bilinearly interpolates), one
     * ramp color per cell. Honest limits, deliberate: a lattice of flat
     * cells, not a per-pixel gradient surface; values outside the plausible
     * sea-temperature band (-2..40 C) are skipped; and the surface rebuilds
     * with the render cache, so it follows the same pan-debounce thresholds
     * as the isobars and waves.
     */
    private fun prepareSstHeatmap(
        tileBox: RotatedTileBox,
        repository: GribRepository,
        timestamp: Long,
        cells: MutableList<SstCell>
    ) {
        val bounds = tileBox.latLonBounds
        val step = if (tileBox.zoom > 10) 0.25 else 0.5
        val minLat = floor(min(bounds.top, bounds.bottom) / step) * step
        val maxLat = ceil(max(bounds.top, bounds.bottom) / step) * step
        val minLon = floor(bounds.left / step) * step
        val maxLon = ceil(bounds.right / step) * step

        for (lat in generateSequence(minLat) { it + step }.takeWhile { it < maxLat }) {
            for (lon in generateSequence(minLon) { it + step }.takeWhile { it < maxLon }) {
                val seaTempK = repository.getSeaTemp(lat + step / 2, lon + step / 2, timestamp) ?: continue
                val tempC = seaTempK - 273.15
                if (tempC < -2.0 || tempC > 40.0) continue
                cells.add(SstCell(lat, lon, step, sstColorOf(tempC)))
            }
        }
    }

    /** E64: the classic SST color ramp (deep blue -> cyan -> green -> yellow -> red), linear between stops. */
    private fun sstColorOf(tempC: Double): Int {
        val stops = arrayOf(
            -2.0 to intArrayOf(30, 60, 120),
            6.0 to intArrayOf(40, 120, 200),
            12.0 to intArrayOf(60, 180, 220),
            18.0 to intArrayOf(120, 210, 120),
            22.0 to intArrayOf(250, 220, 90),
            26.0 to intArrayOf(240, 140, 50),
            32.0 to intArrayOf(200, 40, 40)
        )
        if (tempC <= stops.first().first) {
            val c = stops.first().second
            return android.graphics.Color.argb(SST_HEATMAP_ALPHA, c[0], c[1], c[2])
        }
        if (tempC >= stops.last().first) {
            val c = stops.last().second
            return android.graphics.Color.argb(SST_HEATMAP_ALPHA, c[0], c[1], c[2])
        }
        for (i in 0 until stops.size - 1) {
            val (t0, c0) = stops[i]
            val (t1, c1) = stops[i + 1]
            if (tempC in t0..t1) {
                val f = ((tempC - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
                val r = (c0[0] + f * (c1[0] - c0[0])).toInt()
                val g = (c0[1] + f * (c1[1] - c0[1])).toInt()
                val b = (c0[2] + f * (c1[2] - c0[2])).toInt()
                return android.graphics.Color.argb(SST_HEATMAP_ALPHA, r, g, b)
            }
        }
        val c = stops.last().second
        return android.graphics.Color.argb(SST_HEATMAP_ALPHA, c[0], c[1], c[2])
    }

    /**
     * E69: the wind-speed heatmap lattice, the direct mirror of the E64
     * SST surface. One interpolated sample at each cell's CENTER (the
     * repository's getWindVector already bilinearly interpolates), one
     * ramp color per cell. Honest limits, deliberate: speeds above the
     * ramp's top stop clamp to the top color (no skip guard; there is no
     * implausible low bound either - calm reads as the bottom color).
     */
    private fun prepareWindHeatmap(
        tileBox: RotatedTileBox,
        repository: GribRepository,
        timestamp: Long,
        cells: MutableList<WindCell>
    ) {
        val bounds = tileBox.latLonBounds
        val step = if (tileBox.zoom > 10) 0.25 else 0.5
        val minLat = floor(min(bounds.top, bounds.bottom) / step) * step
        val maxLat = ceil(max(bounds.top, bounds.bottom) / step) * step
        val minLon = floor(bounds.left / step) * step
        val maxLon = ceil(bounds.right / step) * step

        for (lat in generateSequence(minLat) { it + step }.takeWhile { it < maxLat }) {
            for (lon in generateSequence(minLon) { it + step }.takeWhile { it < maxLon }) {
                val speed = repository.getWindVector(lat + step / 2, lon + step / 2, timestamp)?.speed ?: continue
                cells.add(WindCell(lat, lon, step, windColorOf(speed)))
            }
        }
    }

    /**
     * E69: the wind-speed color ramp (soft blue calm -> teal -> green ->
     * amber -> orange -> red -> violet at 30 m/s), linear between stops;
     * a planning visual, not a calibrated scale.
     */
    private fun windColorOf(speedMs: Double): Int {
        val stops = arrayOf(
            0.0 to intArrayOf(120, 160, 210),
            5.0 to intArrayOf(90, 190, 160),
            10.0 to intArrayOf(200, 220, 90),
            15.0 to intArrayOf(245, 180, 60),
            20.0 to intArrayOf(235, 110, 50),
            25.0 to intArrayOf(210, 50, 45),
            30.0 to intArrayOf(170, 40, 140)
        )
        if (speedMs <= stops.first().first) {
            val c = stops.first().second
            return android.graphics.Color.argb(WIND_HEATMAP_ALPHA, c[0], c[1], c[2])
        }
        if (speedMs >= stops.last().first) {
            val c = stops.last().second
            return android.graphics.Color.argb(WIND_HEATMAP_ALPHA, c[0], c[1], c[2])
        }
        for (i in 0 until stops.size - 1) {
            val (t0, c0) = stops[i]
            val (t1, c1) = stops[i + 1]
            if (speedMs in t0..t1) {
                val f = ((speedMs - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
                val r = (c0[0] + f * (c1[0] - c0[0])).toInt()
                val g = (c0[1] + f * (c1[1] - c0[1])).toInt()
                val b = (c0[2] + f * (c1[2] - c0[2])).toInt()
                return android.graphics.Color.argb(WIND_HEATMAP_ALPHA, r, g, b)
            }
        }
        val c = stops.last().second
        return android.graphics.Color.argb(WIND_HEATMAP_ALPHA, c[0], c[1], c[2])
    }

    private fun prepareWaves(tileBox: RotatedTileBox, repository: GribRepository, timestamp: Long, vectors: MutableList<WaveVector>) {
        val bounds = tileBox.latLonBounds
        val step = when {
            tileBox.zoom > 12 -> 0.1
            tileBox.zoom > 9 -> 0.25
            tileBox.zoom > 7 -> 0.5
            else -> 1.0
        }

        val minLat = floor(min(bounds.top, bounds.bottom) / step) * step
        val maxLat = ceil(max(bounds.top, bounds.bottom) / step) * step
        val minLon = floor(bounds.left / step) * step
        val maxLon = ceil(bounds.right / step) * step

        for (lat in generateSequence(minLat) { it + step }.takeWhile { it <= maxLat }) {
            for (lon in generateSequence(minLon) { it + step }.takeWhile { it <= maxLon }) {
                // EB1-13 (approved): try the full vector first (height +
                // direction -> arrow); fall back to the height-only query so
                // wave height is never discarded just because the file has no
                // direction field.
                val wave = repository.getWaveData(lat, lon, timestamp)
                val height = wave?.height ?: repository.getWaveHeight(lat, lon, timestamp) ?: continue
                if (height < 0.1) continue
                // E63: the mean wave period (10-0-15) completes the sea-state
                // readout when the file carries it.
                val period = repository.getWavePeriod(lat, lon, timestamp)

                val length = (height * 15.0).toFloat().coerceIn(15f, 80f)
                val label = if (height > 0.4) getWaveLabel(height, period) else null

                vectors.add(WaveVector(lat, lon, length, wave?.direction?.toFloat(), label))
            }
        }
    }

    override fun onSingleTap(point: PointF, tileBox: RotatedTileBox): Boolean = false
    override fun onLongPressEvent(point: PointF, tileBox: RotatedTileBox): Boolean = false

    override fun destroyLayer() {
        super.destroyLayer()
        layerScope.cancel()
    }
}
