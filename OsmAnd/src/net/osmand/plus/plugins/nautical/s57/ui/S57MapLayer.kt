package net.osmand.plus.plugins.nautical.s57.ui

import androidx.core.content.ContextCompat
import net.osmand.plus.R
import android.content.Context
import android.graphics.*
import android.util.LruCache
import java.util.Locale
import net.osmand.data.LatLon
import net.osmand.data.PointDescription
import net.osmand.data.RotatedTileBox
import net.osmand.plus.OsmandApplication
import net.osmand.plus.views.OsmandMapTileView
import net.osmand.plus.plugins.nautical.s57.S57Geometry
import net.osmand.plus.plugins.nautical.s57.S57SpatialIndex
import net.osmand.plus.plugins.nautical.s57.S57Object
import net.osmand.plus.plugins.nautical.s57.style.S52SymbolManager
import net.osmand.plus.plugins.nautical.s57.style.S57FeatureStylizer
import net.osmand.plus.plugins.nautical.s57.style.S57GeometryOptimizer
import net.osmand.plus.plugins.nautical.s57.style.S57StyleRule
import net.osmand.plus.plugins.nautical.s57.style.SymbolId
import net.osmand.plus.views.layers.ContextMenuLayer.IContextMenuProvider
import net.osmand.plus.views.layers.MapSelectionResult
import net.osmand.plus.views.layers.MapSelectionRules
import net.osmand.plus.views.layers.base.OsmandMapLayer
import net.osmand.plus.plugins.nautical.NauticalPlugin
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

class S57MapLayer(context: Context, private val indexManager: S57SpatialIndex) : OsmandMapLayer(context), IContextMenuProvider {

    private val app = context.applicationContext as OsmandApplication
    private val criticalHazards = setOf("UWTROC", "WRECKS", "OBSTRN", "LIGHTS", "BOYLAT", "BCNLAT", "BOYCAR", "BCNCAR", "BOYSAW", "BCNSAW", "BOYISD")
    private val overheadClearanceAcronyms = setOf("BRIDGE", "CBLOHD", "PIPOHD")

    private val overheadWarningHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        color = ContextCompat.getColor(context, R.color.nautical_s57_overhead_warning)
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_day_black)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val soundingMainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }
    private val soundingSubscriptPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }
    private val soundingHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.LEFT
    }
    private val soundingSubscriptHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.LEFT
    }

    private val sectorPath = Path()
    private val sectorArcRect = RectF()
    private val sectorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sectorStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }

    private val speedLimitWarningPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }

    private val clearanceBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val clearanceBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
        textSize = 18f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val clearanceBadgeRect = RectF()

    // Permanent S-63 warning banner (S-63 1.2.1 SSE 25 / SSE 27): res/ is
    // outside the plugin tree, so the spec message bodies ride as literal
    // strings behind nautical_s63_error_prefix, following the SSE 25 toast
    // precedent in S63BridgeStream.
    private val credentialStore by lazy {
        net.osmand.plus.plugins.nautical.s63.ui.S63CredentialStore(app)
    }
    private var chartWarningLines: List<String> = emptyList()
    private var chartWarningKey: String? = null
    private var chartWarningComputedAt = 0L

    private val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val bannerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
    }

    private fun drawClearanceBadge(
        canvas: Canvas,
        x: Float,
        y: Float,
        verclr: Double,
        tideHeight: Double,
        mastHeight: Double,
        scale: Float,
        isNight: Boolean,
        isCable: Boolean = false
    ) {
        val state = NauticalPlugin.engine?.getCurrentState()
        val airTempC = state?.outsideTemperature?.let {
            if (it > 100.0) it - 273.15 else it
        }
        // No temperature sensor -> no thermal sag estimate: never fabricate
        // a 20C reading; realTimeClearance is then simply verclr - tideHeight.
        val thermalSagM = if (isCable && airTempC != null && airTempC > 25.0) {
            (airTempC - 25.0) * 0.05
        } else {
            0.0
        }

        val realTimeClearance = (verclr - tideHeight - thermalSagM).coerceAtLeast(0.0)
        val safetyMargin = 1.0
        val isSafe = realTimeClearance > (mastHeight + safetyMargin)

        clearanceBadgeBgPaint.color = when {
            isNight && isSafe -> ContextCompat.getColor(context, R.color.nautical_s57_safe_fill_night)
            isNight && !isSafe -> ContextCompat.getColor(context, R.color.nautical_s57_unsafe_fill_night)
            isSafe -> ContextCompat.getColor(context, R.color.nautical_s57_safe_fill_day)
            else -> ContextCompat.getColor(context, R.color.nautical_s57_unsafe_fill_day)
        }

        clearanceBadgeTextPaint.textSize = 11f * scale
        val text = if (thermalSagM > 0.0) {
            String.format(Locale.US, "▲ %.1fm [SAG -%.2fm]", realTimeClearance, thermalSagM)
        } else {
            String.format(Locale.US, "▲ %.1fm", realTimeClearance)
        }
        val textW = clearanceBadgeTextPaint.measureText(text)
        val badgeW = textW + (12f * scale)
        val badgeH = 18f * scale

        clearanceBadgeRect.set(x - badgeW / 2f, y - badgeH / 2f, x + badgeW / 2f, y + badgeH / 2f)
        canvas.drawRoundRect(clearanceBadgeRect, 4f * scale, 4f * scale, clearanceBadgeBgPaint)
        canvas.drawText(text, x, y + (clearanceBadgeTextPaint.textSize * 0.35f), clearanceBadgeTextPaint)
    }

    override fun initLayer(view: OsmandMapTileView) {
        super.initLayer(view)
    }

    // Coroutine scope for background processing
    private val layerScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    
    // Cache for prepared features for a given view (bounding box + zoom)
    private val preparedFeaturesCache = LruCache<String, List<PreparedFeature>>(20)
    
    @Volatile
    private var lastQueryKey: String? = null
    private var updateJob: Job? = null

    // Cache for hazards to avoid UI thread DB queries
    private var hazardFeatures: List<S57Object> = emptyList()
    private var lastHazardQueryBounds: RectF? = null

    private data class PreparedGeometry(
        val geometry: S57Geometry,
        val jtsGeometry: com.vividsolutions.jts.geom.Geometry? = null,
        val path: Path? = null,
        val soundingDepth: Double? = null,
        val soundingIntPart: String? = null,
        val soundingFracDigit: String? = null,
        val isTideAdjusted: Boolean = false
    )

    private data class PreparedFeature(
        val originalObject: S57Object,
        val featureId: Long,
        val acronym: String,
        val style: S57StyleRule,
        val preparedGeometries: List<PreparedGeometry>,
        val attributes: Map<String, String>
    )

    override fun drawInScreenPixels(): Boolean = true

    fun clearCache() {
        preparedFeaturesCache.evictAll()
        lastQueryKey = null
    }

    /**
     * Permanent S-63 warnings for the chart cells in view (S-63 1.2.1
     * SSE 25 and SSE 27): an expired permit and a non-sequential update
     * sequence each require a standing warning while the affected cell is
     * displayed, not a once-per-session toast. Recomputed at most once per
     * view key and otherwise at most every 30 seconds so a mid-session
     * permit import or re-index is picked up.
     */
    private fun computeChartWarnings(tileBox: RotatedTileBox): List<String> {
        val chartBounds = indexManager.getChartBounds()
        if (chartBounds.isEmpty()) return emptyList()
        val view = tileBox.latLonBounds
        val viewLatMin = minOf(view.top, view.bottom)
        val viewLatMax = maxOf(view.top, view.bottom)
        val viewLonMin = minOf(view.left, view.right)
        val viewLonMax = maxOf(view.left, view.right)
        val expiredCells = mutableSetOf<String>()
        val notUpToDate = mutableSetOf<String>()
        for ((path, b) in chartBounds) {
            // Chart bounds are per file; the banner is keyed per cell.
            val cellName = path.substringAfterLast('/').substringBefore('.').uppercase()
            if (b[1] < viewLatMin || b[0] > viewLatMax) continue
            val lonRanges = if (b[2] <= b[3]) listOf(b[2] to b[3]) else listOf(b[2] to 180.0, -180.0 to b[3])
            if (lonRanges.none { (lo, hi) -> lo <= viewLonMax && hi >= viewLonMin }) continue
            val expiry = credentialStore.getExpiryDate(cellName)
            if (expiry != null && net.osmand.plus.plugins.nautical.s63.crypto.S63PermitGenerator.isExpired(expiry)) {
                expiredCells.add(cellName)
            }
            if (indexManager.notUpToDateCells.value.contains(cellName)) {
                notUpToDate.add(cellName)
            }
        }
        val lines = mutableListOf<String>()
        if (expiredCells.isNotEmpty()) {
            lines.add(app.getString(
                R.string.nautical_s63_error_prefix,
                app.getString(R.string.nautical_s63_sse25_banner, expiredCells.sorted().joinToString())
            ))
        }
        if (notUpToDate.isNotEmpty()) {
            lines.add(app.getString(
                R.string.nautical_s63_error_prefix,
                app.getString(R.string.nautical_s63_sse27_banner, notUpToDate.sorted().joinToString())
            ))
        }
        return lines
    }

    private fun drawChartWarningBanner(canvas: Canvas, tileBox: RotatedTileBox, isNight: Boolean, queryKey: String) {
        val now = System.currentTimeMillis()
        if (queryKey != chartWarningKey || now - chartWarningComputedAt > 30_000L) {
            chartWarningKey = queryKey
            chartWarningComputedAt = now
            chartWarningLines = computeChartWarnings(tileBox)
        }
        if (chartWarningLines.isEmpty()) return

        val scale = (tileBox.density * (tileBox.zoom / 15f)).coerceAtLeast(1.0f)
        val textSize = 12f * scale
        bannerTextPaint.textSize = textSize
        bannerTextPaint.color = ContextCompat.getColor(
            context,
            if (isNight) R.color.nautical_night_vision_primary else R.color.nautical_day_amber_dark
        )
        bannerHaloPaint.textSize = textSize
        bannerHaloPaint.strokeWidth = 3f * scale
        bannerHaloPaint.alpha = 200

        val lineH = textSize * 1.3f
        var y = (16f * scale) + textSize
        val x = canvas.width / 2f
        for (line in chartWarningLines) {
            canvas.drawText(line, x, y, bannerHaloPaint)
            canvas.drawText(line, x, y, bannerTextPaint)
            y += lineH
        }
    }

    override fun collectObjectsFromPoint(result: MapSelectionResult, rules: MapSelectionRules) {
        val point = result.point
        val tileBox = result.tileBox
        val minRadiusPx = 24f * application.resources.displayMetrics.density
        val baseRadius = getScaledTouchRadius(application, tileBox.defaultRadiusPoi) * TOUCH_RADIUS_MULTIPLIER
        val radius = maxOf(baseRadius, minRadiusPx)
        
        // Approximate degrees per pixel
        val degPerPix = 360.0 / (256.0 * 2.0.pow(tileBox.zoom))
        val radiusDeg = radius * degPerPix

        val queryKey = lastQueryKey ?: return
        val preparedFeatures = preparedFeaturesCache.get(queryKey) ?: return
        
        val factory = com.vividsolutions.jts.geom.GeometryFactory()
        val lon = tileBox.getLonFromPixel(point.x, point.y)
        val lat = tileBox.getLatFromPixel(point.x, point.y)
        val touchPoint = factory.createPoint(com.vividsolutions.jts.geom.Coordinate(lon, lat))
        
        for (pf in preparedFeatures) {
            for (pg in pf.preparedGeometries) {
                val jtsGeo = pg.jtsGeometry ?: pg.geometry.toJtsGeometry(factory)
                if (jtsGeo != null) {
                    val dist = jtsGeo.distance(touchPoint)
                    if (dist < radiusDeg) {
                        result.collect(pf.originalObject, this)
                        break 
                    }
                }
            }
        }
    }

    override fun getObjectLocation(o: Any?): LatLon? {
        if (o is S57Object) {
            return when (val geo = o.geometries.firstOrNull()) {
                is S57Geometry.Point -> geo.position
                is S57Geometry.Line -> geo.nodes.firstOrNull()
                is S57Geometry.Area -> geo.boundaries.firstOrNull()?.firstOrNull()
                else -> null
            }
        }
        return null
    }

    override fun getObjectName(o: Any?): PointDescription? {
        if (o is S57Object) {
            val name = o.attributes["OBJNAM"] ?: o.acronym
            return PointDescription(PointDescription.POINT_TYPE_POI, name)
        }
        return null
    }

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        val app = context.applicationContext as OsmandApplication
        if (app.settings.APPLICATION_MODE.get() != net.osmand.plus.settings.backend.ApplicationMode.BOAT) {
            return
        }
        val mode = app.settings.NAUTICAL_DISPLAY_MODE.get()
        val isNight = net.osmand.plus.plugins.nautical.NauticalPlugin.isNightVision(app) || (mode == net.osmand.plus.settings.enums.NauticalDisplayMode.DARK)
        val isSunlight = mode == net.osmand.plus.settings.enums.NauticalDisplayMode.SUNLIGHT
        textPaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_data) else ContextCompat.getColor(context, R.color.nautical_day_black)
        
        val safetyDepth = app.settings.getCustomRenderProperty("safetyContour", "5.0").get().toDoubleOrNull() ?: 5.0
        val shallowDepth = app.settings.getCustomRenderProperty("shallowContour", "2.0").get().toDoubleOrNull() ?: 2.0

        val draft = app.settings.NAUTICAL_VESSEL_DRAFT.get().toDouble()
        val ukc = app.settings.NAUTICAL_SAFETY_MARGIN.get().toDouble()
        val marineState = net.osmand.plus.plugins.nautical.NauticalPlugin.engine?.marineStateFlow?.value
        val tideHeight = marineState?.tide?.heightNow ?: 0.0
        val effectiveSafetyDepth = (draft + ukc - tideHeight).coerceAtLeast(0.5)

        val ownLoc = app.locationProvider.lastKnownLocation
        val sog = marineState?.speedOverGround ?: (ownLoc?.speed?.toDouble() ?: 0.0)
        net.osmand.plus.plugins.nautical.engine.NauticalSpeedLimitSentry.getInstance(app).evaluateSpeedLimit(ownLoc?.latitude, ownLoc?.longitude, sog)

        val bounds = tileBox.latLonBounds
        // Quantize bounds to reduce cache thrashing
        val qTop = (bounds.top * 100).toInt() / 100.0
        val qLeft = (bounds.left * 100).toInt() / 100.0
        val qBottom = (bounds.bottom * 100).toInt() / 100.0
        val qRight = (bounds.right * 100).toInt() / 100.0
        val qRotate = (tileBox.rotate / 5).toInt() * 5 // Quantize rotation to 5 degrees
        val unitIdx = app.settings.NAUTICAL_DEPTH_UNITS.get()
        val tideAdj = if (app.settings.NAUTICAL_DYNAMIC_TIDE_DEPTH_ENABLED.get()) (marineState?.tide?.heightNow?.times(10)?.toInt() ?: 0) else 0
        
        val queryKey = "${tileBox.zoom}_${qTop}_${qLeft}_${qBottom}_${qRight}_${qRotate}_${unitIdx}_$tideAdj"

        drawChartWarningBanner(canvas, tileBox, isNight, queryKey)

        val preparedFeatures = preparedFeaturesCache.get(queryKey)
        
        if (preparedFeatures == null) {
            if (lastQueryKey != queryKey) {
                lastQueryKey = queryKey
                triggerPrepareFeatures(queryKey, tileBox, safetyDepth, shallowDepth)
            }
            drawCriticalHazardsFromCache(canvas, tileBox, isNight)
            return
        }

        val showRestricted = app.settings.NAUTICAL_RESTRICTED_AREAS_ENABLED.get()

        for (pf in preparedFeatures) {
            if (tileBox.zoom < 12 && (pf.acronym == "DEPCNT" || pf.acronym == "SOUNDG")) continue
            if (!showRestricted && (pf.acronym == "RESARE" || pf.acronym == "CTNARE" || pf.acronym == "MIPARE")) continue

            val style = pf.style
            // EB5-11 Phase 5: the S-52 display-category filter marked this
            // feature outside the mariner's selected category.
            if (style.hidden) continue
            val scale = (tileBox.density * (tileBox.zoom / 15f)).coerceAtLeast(1.0f)
            val isOverheadObstruction = pf.acronym in overheadClearanceAcronyms
            
            for (pg in pf.preparedGeometries) {
                if (!isGeometryInViewport(pg.geometry, tileBox)) continue

                when (val geometry = pg.geometry) {
                    is S57Geometry.Point -> {
                        val x = tileBox.getPixXFromLatLon(geometry.position.latitude, geometry.position.longitude)
                        val y = tileBox.getPixYFromLatLon(geometry.position.latitude, geometry.position.longitude)
                        
                        if (pf.acronym == "SOUNDG") {
                            val depth = pg.soundingDepth ?: continue
                            if (depth > safetyDepth * 2.0 && tileBox.zoom < 14) {
                                continue
                            }

                            val intPart = pg.soundingIntPart
                            val fracPart = pg.soundingFracDigit
                            if (intPart == null || fracPart == null) continue
                            // A negative sounding is a drying height (S-57
                            // value above the vertical datum, possibly
                            // tide-adjusted). INT 1 and the S-52 presentation
                            // library draw the magnitude underlined (the
                            // SOUNDSA drying-height underline convention)
                            // instead of clamping it to zero, so the sign is
                            // dropped here and the value is underlined below.
                            val isDrying = intPart.startsWith("-")
                            val displayInt = if (isDrying) intPart.substring(1) else intPart

                            val baseTextSize = (if (isSunlight) 30f else 22f) * scale
                            val subTextSize = baseTextSize * 0.75f

                            val (textColor, alphaVal, isBold) = when {
                                isNight -> {
                                    val isShallow = depth <= safetyDepth
                                    val c = if (isShallow) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_night_vision_data)
                                    Triple(c, 255, isShallow)
                                }
                                depth <= safetyDepth -> {
                                    val c = ContextCompat.getColor(context, R.color.nautical_day_red_deep)
                                    Triple(c, 255, true)
                                }
                                depth <= safetyDepth * 2.0 -> {
                                    val c = ContextCompat.getColor(context, R.color.nautical_day_slate)
                                    Triple(c, 230, isSunlight)
                                }
                                else -> {
                                    val c = ContextCompat.getColor(context, R.color.nautical_day_slate_light)
                                    Triple(c, 153, false)
                                }
                            }

                            soundingMainPaint.color = textColor
                            soundingMainPaint.alpha = alphaVal
                            soundingMainPaint.textSize = baseTextSize
                            soundingMainPaint.typeface = if (isBold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT

                            soundingSubscriptPaint.color = textColor
                            soundingSubscriptPaint.alpha = alphaVal
                            soundingSubscriptPaint.textSize = subTextSize
                            soundingSubscriptPaint.typeface = if (isBold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT

                            val haloColor = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_bg) else ContextCompat.getColor(context, R.color.nautical_map_text)
                            val haloAlpha = (alphaVal * 0.85f).toInt()

                            soundingHaloPaint.color = haloColor
                            soundingHaloPaint.alpha = haloAlpha
                            soundingHaloPaint.textSize = baseTextSize
                            soundingHaloPaint.strokeWidth = 3f * scale
                            soundingHaloPaint.typeface = soundingMainPaint.typeface

                            soundingSubscriptHaloPaint.color = haloColor
                            soundingSubscriptHaloPaint.alpha = haloAlpha
                            soundingSubscriptHaloPaint.textSize = subTextSize
                            soundingSubscriptHaloPaint.strokeWidth = 2.5f * scale
                            soundingSubscriptHaloPaint.typeface = soundingSubscriptPaint.typeface

                            val intWidth = soundingMainPaint.measureText(displayInt)
                            val fracWidth = soundingSubscriptPaint.measureText(fracPart)
                            val totalWidth = intWidth + fracWidth
                            val startX = x - (totalWidth / 2f)
                            val startY = y + (baseTextSize * 0.35f)
                            val fracX = startX + intWidth
                            val fracY = startY + (baseTextSize * 0.25f)

                            canvas.drawText(displayInt, startX, startY, soundingHaloPaint)
                            canvas.drawText(fracPart, fracX, fracY, soundingSubscriptHaloPaint)

                            canvas.drawText(displayInt, startX, startY, soundingMainPaint)
                            canvas.drawText(fracPart, fracX, fracY, soundingSubscriptPaint)

                            if (isDrying) {
                                fillPaint.color = textColor
                                fillPaint.alpha = alphaVal
                                val underlineY = startY + (3f * scale)
                                canvas.drawRect(
                                    startX - (1f * scale), underlineY,
                                    startX + totalWidth + (1f * scale), underlineY + (1.5f * scale), fillPaint
                                )
                            }

                            if (pg.isTideAdjusted) {
                                val dotX = fracX + fracWidth + (3f * scale)
                                val dotY = fracY - (subTextSize * 0.25f)
                                canvas.drawCircle(dotX, dotY, 2f * scale, soundingMainPaint)
                            }

                            if (style.s52SecondarySymbolName != null) {
                                // EB5-11 Phase 4 (SOUNDG03): the swept-sounding
                                // or low-accuracy glyph resolved by the
                                // conditional symbology procedure, stamped at
                                // the sounding position (the glyph's own pivot
                                // centers it). The sounding text itself stays
                                // the plugin's renderer.
                                S52SymbolManager.drawS52NamedSymbol(canvas, style.s52SecondarySymbolName, x, y, isNight, scale, isSunlight, context)
                            }
                        } else {
                            if (pf.acronym == "LIGHTS") {
                                val s1 = pf.attributes["SECTR1"]?.toDoubleOrNull()
                                val s2 = pf.attributes["SECTR2"]?.toDoubleOrNull()
                                if (s1 != null && s2 != null) {
                                    val valnmr = pf.attributes["VALNMR"]?.toDoubleOrNull() ?: 5.0
                                    val col = pf.attributes["COLOUR"] ?: "1"
                                    val p = pg.geometry as? S57Geometry.Point
                                    if (p != null) {
                                        drawLightSectorArc(canvas, tileBox, p.position.latitude, p.position.longitude, x, y, s1, s2, valnmr, col, isNight)
                                    }
                                }
                            }
                            if (isOverheadObstruction) {
                                val pulse = (kotlin.math.sin((System.currentTimeMillis() % 1000L) / 1000.0 * Math.PI * 2.0) * 0.5 + 0.5).toFloat()
                                canvas.drawCircle(x, y, (16f + 6f * pulse) * scale, overheadWarningHaloPaint)
                            }
                            if (pf.acronym in overheadClearanceAcronyms) {
                                val verclr = pf.attributes["VERCLR"]?.toDoubleOrNull()
                                if (verclr != null) {
                                    val mastH = app.settings.getCustomRenderProperty("mastHeight", "15.0").get().toDoubleOrNull() ?: 15.0
                                    drawClearanceBadge(canvas, x, y - (16f * scale), verclr, tideHeight, mastH, scale, isNight, isCable = (pf.acronym == "CBLOHD"))
                                }
                            }
                            if (style.s52SymbolName != null && S52SymbolManager.drawS52NamedSymbol(canvas, style.s52SymbolName, x, y, isNight, scale, isSunlight, context)) {
                                // EB5-11: rendered from the S-52 Presentation
                                // Library .dai vector data.
                            } else if (style.symbolId != null) {
                                S52SymbolManager.drawSymbol(canvas, style.symbolId, x, y, isNight, scale, isSunlight)
                            } else if (style.strokeColor != null) {
                                strokePaint.color = (style.strokeColor.getColor(isNight) or 0xFF000000.toInt())
                                strokePaint.alpha = 255
                            }
                            if (style.s52SecondarySymbolName != null) {
                                // EB5-11 Phase 4: the conditional symbology
                                // supplement stamp (e.g. the QUAPOS01
                                // position-approximate marker); each
                                // symbol's own pivot carries its designed
                                // offset from the feature position.
                                S52SymbolManager.drawS52NamedSymbol(canvas, style.s52SecondarySymbolName, x, y, isNight, scale, isSunlight, context)
                            }
                        }
                    }
                    is S57Geometry.Line -> {
                        val path = pg.path
                        if (path != null) {
                            if (isOverheadObstruction) {
                                canvas.drawPath(path, overheadWarningHaloPaint)
                            }
                            if (style.strokeColor != null) {
                                strokePaint.color = (style.strokeColor.getColor(isNight) or 0xFF000000.toInt())
                                strokePaint.alpha = 255
                                strokePaint.strokeWidth = style.strokeWidth * scale * (if (isSunlight) 2.0f else 1.0f)
                                // EB5-11 Phase 4 (QUAPOS01): the inaccurate-position
                                // dashed presentation for low-quality lines.
                                strokePaint.pathEffect = style.dashEffect?.let { android.graphics.DashPathEffect(it, 0f) }
                                canvas.drawPath(path, strokePaint)
                                strokePaint.pathEffect = null
                            }
                            if (pf.acronym in overheadClearanceAcronyms) {
                                val verclr = pf.attributes["VERCLR"]?.toDoubleOrNull()
                                if (verclr != null) {
                                    val pts = (geometry as? S57Geometry.Line)?.nodes
                                    if (!pts.isNullOrEmpty()) {
                                        val midP = pts[pts.size / 2]
                                        val midX = tileBox.getPixXFromLatLon(midP.latitude, midP.longitude)
                                        val midY = tileBox.getPixYFromLatLon(midP.latitude, midP.longitude)
                                        val mastH = app.settings.getCustomRenderProperty("mastHeight", "15.0").get().toDoubleOrNull() ?: 15.0
                                        drawClearanceBadge(canvas, midX, midY, verclr, tideHeight, mastH, scale, isNight, isCable = (pf.acronym == "CBLOHD"))
                                    }
                                }
                            }
                            val tssViolatedId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedTssFeatureId
                            val subHazardId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedSubmarineHazardFeatureId
                            val milHazardId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedMilitaryAreaFeatureId
                            val aquaHazardId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedAquacultureFeatureId
                            if ((tssViolatedId != null && pf.featureId == tssViolatedId) || (subHazardId != null && pf.featureId == subHazardId) || (milHazardId != null && pf.featureId == milHazardId) || (aquaHazardId != null && pf.featureId == aquaHazardId)) {
                                val isAqua = (aquaHazardId != null && pf.featureId == aquaHazardId)
                                speedLimitWarningPaint.color = if (isAqua) (if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_day_amber_dark)) else (if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_day_red_vivid))
                                speedLimitWarningPaint.strokeWidth = 4f * scale
                                canvas.drawPath(path, speedLimitWarningPaint)
                            }
                        }
                    }
                    is S57Geometry.Area -> {
                        val path = pg.path
                        if (path != null) {
                            if (isOverheadObstruction) {
                                canvas.drawPath(path, overheadWarningHaloPaint)
                            }
                            if (pf.acronym in overheadClearanceAcronyms) {
                                val verclr = pf.attributes["VERCLR"]?.toDoubleOrNull()
                                if (verclr != null) {
                                    val p0 = (geometry as? S57Geometry.Area)?.boundaries?.firstOrNull()?.firstOrNull()
                                    if (p0 != null) {
                                        val midX = tileBox.getPixXFromLatLon(p0.latitude, p0.longitude)
                                        val midY = tileBox.getPixYFromLatLon(p0.latitude, p0.longitude)
                                        val mastH = app.settings.getCustomRenderProperty("mastHeight", "15.0").get().toDoubleOrNull() ?: 15.0
                                        drawClearanceBadge(canvas, midX, midY, verclr, tideHeight, mastH, scale, isNight, isCable = (pf.acronym == "CBLOHD"))
                                    }
                                }
                            }
                            val tssViolatedId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedTssFeatureId
                            val subHazardId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedSubmarineHazardFeatureId
                            val milHazardId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedMilitaryAreaFeatureId
                            val aquaHazardId = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedAquacultureFeatureId
                            if ((tssViolatedId != null && pf.featureId == tssViolatedId) || (subHazardId != null && pf.featureId == subHazardId) || (milHazardId != null && pf.featureId == milHazardId) || (aquaHazardId != null && pf.featureId == aquaHazardId)) {
                                val isAqua = (aquaHazardId != null && pf.featureId == aquaHazardId)
                                speedLimitWarningPaint.color = if (isAqua) (if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_day_amber_dark)) else (if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_day_red_vivid))
                                speedLimitWarningPaint.strokeWidth = 4f * scale
                                canvas.drawPath(path, speedLimitWarningPaint)
                            }
                            if (pf.acronym == "DEPARE") {
                                val drval1 = pf.attributes["DRVAL1"]?.toDoubleOrNull() ?: 0.0
                                val (areaFill, areaStroke) = when {
                                    drval1 < shallowDepth -> {
                                        // Very Shallow (below the user's shallow
                                        // contour setting): High hazard crimson tint
                                        val f = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_35) else ContextCompat.getColor(context, R.color.nautical_night_vision_crimson_dim_40)
                                        val s = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_night_vision_recording)
                                        Pair(f, s)
                                    }
                                    drval1 < effectiveSafetyDepth -> {
                                        // Shallow (< Effective Safety Depth): Tinted shallow water fill
                                        val f = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_20) else ContextCompat.getColor(context, R.color.nautical_day_cyan_dim_20)
                                        val s = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_muted) else ContextCompat.getColor(context, R.color.nautical_day_cyan_solid)
                                        Pair(f, s)
                                    }
                                    else -> {
                                        // Safe Deep (> Effective Safety Depth): Translucent/clear fill
                                        val f = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_08) else ContextCompat.getColor(context, R.color.nautical_map_transparent)
                                        val s = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_40) else ContextCompat.getColor(context, R.color.nautical_day_cyan_dim_30)
                                        Pair(f, s)
                                    }
                                }
                                fillPaint.color = areaFill
                                fillPaint.alpha = (areaFill ushr 24) and 0xFF
                                canvas.drawPath(path, fillPaint)

                                strokePaint.color = areaStroke
                                strokePaint.alpha = (areaStroke ushr 24) and 0xFF
                                strokePaint.strokeWidth = 1.5f * scale
                                canvas.drawPath(path, strokePaint)
                            } else {
                                // E72: the PLIB area presentation - the AC()
                                // fill token, the AP() pattern and the LC()
                                // boundary style the lookup or the
                                // conditional symbology resolved. Each
                                // resolves independently against the
                                // bundled .dai with the legacy rule as the
                                // fallback (the DEPARE branch above keeps
                                // the user-settings-driven hazard tints by
                                // design).
                                val plibFill = style.s52FillColourToken?.let { token ->
                                    val data = net.osmand.plus.plugins.nautical.s52.PresLib.get(context)
                                    val argb = data?.let { d ->
                                        net.osmand.plus.plugins.nautical.s52.S52Colours.colourOf(
                                            d, net.osmand.plus.plugins.nautical.s52.S52Colours.schemeName(isNight), token
                                        )
                                    }
                                    argb
                                }
                                if (plibFill != null) {
                                    fillPaint.color = plibFill
                                    fillPaint.alpha = 255
                                    canvas.drawPath(path, fillPaint)
                                } else if (style.fillColor != null) {
                                    fillPaint.color = (style.fillColor.getColor(isNight) or 0xFF000000.toInt())
                                    fillPaint.alpha = 255
                                    canvas.drawPath(path, fillPaint)
                                }
                                if (style.s52PatternName != null) {
                                    val patternBounds = android.graphics.RectF()
                                    path.computeBounds(patternBounds, false)
                                    S52SymbolManager.drawS52AreaPattern(canvas, style.s52PatternName, path, patternBounds, isNight, scale, isSunlight, context)
                                }
                                var plibBoundaryDrawn = false
                                val areaGeom = geometry as? S57Geometry.Area
                                if (style.s52BoundaryStyleName != null && areaGeom != null) {
                                    plibBoundaryDrawn = drawS52Boundary(canvas, style.s52BoundaryStyleName, areaGeom, tileBox, isNight, scale, isSunlight, context)
                                }
                                if (!plibBoundaryDrawn && style.strokeColor != null) {
                                    strokePaint.color = (style.strokeColor.getColor(isNight) or 0xFF000000.toInt())
                                    strokePaint.alpha = 255
                                    strokePaint.strokeWidth = style.strokeWidth * scale * (if (isSunlight) 1.5f else 1.0f)
                                    canvas.drawPath(path, strokePaint)
                                }
                            }

                            val speedSentry = net.osmand.plus.plugins.nautical.engine.NauticalSpeedLimitSentry.getInstance(app)
                            if (speedSentry.isZoneViolated(pf.featureId.toString())) {
                                speedLimitWarningPaint.color = if (isNight) ContextCompat.getColor(context, R.color.nautical_night_vision_primary) else ContextCompat.getColor(context, R.color.nautical_day_amber)
                                speedLimitWarningPaint.strokeWidth = 3f * scale
                                canvas.drawPath(path, speedLimitWarningPaint)
                            }

                            // EB5-11 Phase 4: the PLIB area symbols the lookup
                            // and conditional symbology resolved (the area
                            // mark, e.g. ACHARE51, plus a supplement stamp such
                            // as the RESTRN01 ENTRES61 entry-restriction
                            // caution) are stamped at the area centroid, the
                            // S-52 area-symbol convention. The centroid is
                            // the average of the first boundary ring; an
                            // approximation that can fall outside a strongly
                            // concave ring, chosen deliberately over a JTS
                            // interior-point call per drawn frame.
                            if (style.s52SymbolName != null || style.s52SecondarySymbolName != null) {
                                val ring = (geometry as? S57Geometry.Area)?.boundaries?.firstOrNull()
                                if (!ring.isNullOrEmpty()) {
                                    var latSum = 0.0
                                    var lonSum = 0.0
                                    for (p in ring) {
                                        latSum += p.latitude
                                        lonSum += p.longitude
                                    }
                                    val cx = latSum / ring.size
                                    val cy = lonSum / ring.size
                                    val sx = tileBox.getPixXFromLatLon(cx, cy)
                                    val sy = tileBox.getPixYFromLatLon(cx, cy)
                                    if (style.s52SymbolName != null) {
                                        S52SymbolManager.drawS52NamedSymbol(canvas, style.s52SymbolName, sx, sy, isNight, scale, isSunlight, context)
                                    }
                                    if (style.s52SecondarySymbolName != null) {
                                        // Offset below the area mark so the two
                                        // stamps do not overlap (each symbol's
                                        // pivot refines it further).
                                        S52SymbolManager.drawS52NamedSymbol(canvas, style.s52SecondarySymbolName, sx, sy + (30f * scale), isNight, scale, isSunlight, context)
                                    }
                                }
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    /**
     * E72: stamps the PLIB boundary line style (the LC() presentation)
     * along every boundary ring of the area, outer and holes alike. True
     * when at least one ring stamped; the caller keeps the legacy plain
     * stroke otherwise.
     */
    private fun drawS52Boundary(
        canvas: android.graphics.Canvas,
        styleName: String,
        area: S57Geometry.Area,
        tileBox: RotatedTileBox,
        isNight: Boolean,
        scale: Float,
        isSunlight: Boolean,
        context: android.content.Context?
    ): Boolean {
        var any = false
        for (ring in area.boundaries) {
            if (ring.size < 2) continue
            val pts = ArrayList<Pair<Float, Float>>(ring.size)
            for (p in ring) {
                pts.add(Pair(tileBox.getPixXFromLatLon(p.latitude, p.longitude), tileBox.getPixYFromLatLon(p.latitude, p.longitude)))
            }
            if (S52SymbolManager.drawS52BoundaryStyle(canvas, styleName, pts, isNight, scale, isSunlight, context)) any = true
        }
        return any
    }

    private fun isGeometryInViewport(geometry: S57Geometry, tileBox: RotatedTileBox): Boolean {
        return when (geometry) {
            is S57Geometry.Point -> tileBox.containsLatLon(geometry.position.latitude, geometry.position.longitude)
            is S57Geometry.Line -> geometry.nodes.any { tileBox.containsLatLon(it.latitude, it.longitude) }
            is S57Geometry.Area -> geometry.boundaries.any { b -> b.any { p -> tileBox.containsLatLon(p.latitude, p.longitude) } }
            else -> false
        }
    }

    private fun triggerPrepareFeatures(key: String, tileBox: RotatedTileBox, safetyDepth: Double, shallowDepth: Double) {
        updateJob?.cancel()
        updateJob = layerScope.launch {
            val app = context.applicationContext as OsmandApplication
            withContext(Dispatchers.Default) {
                prepareFeatures(key, tileBox, safetyDepth, shallowDepth)
            }
            app.runInUIThread { view.refreshMap() }
        }
    }

    private fun prepareFeatures(key: String, tileBox: RotatedTileBox, safetyDepth: Double, shallowDepth: Double) {
        val bounds = tileBox.latLonBounds
        val latMin = bounds.top.coerceAtMost(bounds.bottom)
        val latMax = bounds.top.coerceAtLeast(bounds.bottom)
        val lonMin = bounds.left.coerceAtMost(bounds.right)
        val lonMax = bounds.left.coerceAtLeast(bounds.right)
        
        val features = indexManager.queryFeatures(latMin, latMax, lonMin, lonMax)
        val tolerance = 0.0001 / tileBox.zoom
        val factory = com.vividsolutions.jts.geom.GeometryFactory()
        // EB5-11 Phase 5: the mariners' S-52 display-category and
        // point-symbol-mode settings, read through the custom-render-property
        // channel (the precedented channel; defaults preserve the current
        // behavior: OTHER never hides, SIMPLIFIED matches the existing mode).
        val s52DisplayCategory = app.settings.getCustomRenderProperty(S57FeatureStylizer.S52_DISPLAY_CATEGORY_PROPERTY, "OTHER").get()
        val s52PointMode = app.settings.getCustomRenderProperty(S57FeatureStylizer.S52_POINT_MODE_PROPERTY, "SIMPLIFIED").get()
        // E62: the mariner's per-object-class display overrides (the ENC
        // manager's mariner-objects sheet writes them); parsed once per
        // prepare pass and threaded into the stylizer like the two
        // settings above.
        val marinerOverrides = net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides.read(app)

        val prepared = features.map { feature ->
            val style = S57FeatureStylizer.getStyleForFeature(feature, safetyDepth, shallowDepth, context, s52DisplayCategory, s52PointMode, marinerOverrides)
            val preparedGeoms = feature.geometries.map { geo ->
                val optimized = S57GeometryOptimizer.optimize(geo, tolerance, feature.acronym)
                var path: Path? = null
                var soundingDepth: Double? = null
                var soundingIntPart: String? = null
                var soundingFracDigit: String? = null
                
                val depthValue = (optimized as? S57Geometry.Point)?.depth
                if (tileBox.zoom >= 12 && feature.acronym == "SOUNDG" && optimized is S57Geometry.Point && depthValue != null) {
                    val depth = depthValue
                    soundingDepth = depth
                    val depthUnit = S57FeatureStylizer.DepthUnit.fromIndex(app.settings.NAUTICAL_DEPTH_UNITS.get())
                    val dynamicTide = app.settings.NAUTICAL_DYNAMIC_TIDE_DEPTH_ENABLED.get()
                    val marineState = net.osmand.plus.plugins.nautical.NauticalPlugin.engine?.marineStateFlow?.value
                    val tideOffset = if (dynamicTide) (marineState?.tide?.heightNow ?: 0.0) else 0.0
                    val (intPart, fracDigit) = S57FeatureStylizer.formatSounding(depth, depthUnit, tideOffset)
                    soundingIntPart = intPart
                    soundingFracDigit = fracDigit
                    val isTideAdj = dynamicTide && tideOffset != 0.0
                    PreparedGeometry(optimized, optimized.toJtsGeometry(factory), path, soundingDepth, soundingIntPart, soundingFracDigit, isTideAdj)
                } else if (optimized is S57Geometry.Line || optimized is S57Geometry.Area) {
                    path = getPathFromGeometry(optimized, tileBox)
                    PreparedGeometry(optimized, optimized.toJtsGeometry(factory), path, soundingDepth, soundingIntPart, soundingFracDigit, false)
                } else {
                    PreparedGeometry(optimized, optimized.toJtsGeometry(factory), path, soundingDepth, soundingIntPart, soundingFracDigit, false)
                }
            }
            PreparedFeature(feature, feature.id, feature.acronym, style, preparedGeoms, feature.attributes)
        }

        // Spatial grid decimation for soundings at zoom < 15 (48dp x 48dp cells, shallowest depth preserved)
        val finalFeatures = if (tileBox.zoom in 12..14) {
            val cellSizePx = 48f * tileBox.density
            val cellMinSoundings = mutableMapOf<Long, Pair<PreparedFeature, Double>>()
            val nonSoundings = mutableListOf<PreparedFeature>()

            for (pf in prepared) {
                if (pf.acronym == "SOUNDG") {
                    val pg = pf.preparedGeometries.firstOrNull()
                    val geo = pg?.geometry as? S57Geometry.Point
                    val depth = pg?.soundingDepth ?: Double.MAX_VALUE
                    if (geo != null) {
                        val px = tileBox.getPixXFromLatLon(geo.position.latitude, geo.position.longitude)
                        val py = tileBox.getPixYFromLatLon(geo.position.latitude, geo.position.longitude)
                        val cx = (px / cellSizePx).toInt()
                        val cy = (py / cellSizePx).toInt()
                        val cellKey = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)
                        val existing = cellMinSoundings[cellKey]
                        if (existing == null || depth < existing.second) {
                            cellMinSoundings[cellKey] = Pair(pf, depth)
                        }
                    } else {
                        nonSoundings.add(pf)
                    }
                } else {
                    nonSoundings.add(pf)
                }
            }

            val result = mutableListOf<PreparedFeature>()
            result.addAll(nonSoundings)
            cellMinSoundings.values.forEach { result.add(it.first) }
            result.sortBy { it.style.priority }
            result
        } else {
            prepared.sortedBy { it.style.priority }
        }

        preparedFeaturesCache.put(key, finalFeatures)
        updateHazardsCache(latMin, latMax, lonMin, lonMax)
    }

    private fun updateHazardsCache(latMin: Double, latMax: Double, lonMin: Double, lonMax: Double) {
        val queryBounds = RectF(lonMin.toFloat(), latMin.toFloat(), lonMax.toFloat(), latMax.toFloat())
        if (lastHazardQueryBounds?.contains(queryBounds) == true) return
        
        layerScope.launch(Dispatchers.IO) {
            val hazards = indexManager.queryFeatures(latMin, latMax, lonMin, lonMax, criticalHazards)
            withContext(Dispatchers.Main) {
                hazardFeatures = hazards
                lastHazardQueryBounds = queryBounds
            }
        }
    }

    private fun drawCriticalHazardsFromCache(canvas: Canvas, tileBox: RotatedTileBox, isNight: Boolean) {
        val features = hazardFeatures
        if (features.isEmpty()) return

        val scale = (tileBox.density * (tileBox.zoom / 15f)).coerceAtLeast(1.0f)

        // EB5-11 Phase 5: the critical-hazards overlay honours the same S-52
        // display-category filter and point-symbol mode as the main chart
        // pass, so a feature the mariner filtered out does not reappear
        // through the overlay (the overlay's always-on nature is kept for
        // the features that remain visible).
        val s52DisplayCategory = app.settings.getCustomRenderProperty(S57FeatureStylizer.S52_DISPLAY_CATEGORY_PROPERTY, "OTHER").get()
        val s52PointMode = app.settings.getCustomRenderProperty(S57FeatureStylizer.S52_POINT_MODE_PROPERTY, "SIMPLIFIED").get()
        // E62: the same mariner overrides as the main pass, so a class the
        // mariner hid does not reappear through this overlay either.
        val marinerOverrides = net.osmand.plus.plugins.nautical.s52.S52MarinerOverrides.read(app)
        val styled = features.mapNotNull { feature ->
            val style = S57FeatureStylizer.getStyleForFeature(feature, 5.0, 2.0, context, s52DisplayCategory, s52PointMode, marinerOverrides)
            if (style.hidden) null else feature to style
        }
        if (styled.isEmpty()) return

        if (tileBox.zoom < 10) {
            val clusterGrid = mutableMapOf<Pair<Int, Int>, Boolean>()
            val bucketSize = 16f * tileBox.density

            for ((feature, _) in styled) {
                for (geo in feature.geometries) {
                    if (geo is S57Geometry.Point) {
                        if (tileBox.containsLatLon(geo.position.latitude, geo.position.longitude)) {
                            val px = tileBox.getPixXFromLatLon(geo.position.latitude, geo.position.longitude)
                            val py = tileBox.getPixYFromLatLon(geo.position.latitude, geo.position.longitude)
                            val bucketX = (px / bucketSize).toInt()
                            val bucketY = (py / bucketSize).toInt()
                            clusterGrid[bucketX to bucketY] = true
                        }
                    }
                }
            }

            for ((bucket, _) in clusterGrid) {
                val cx = (bucket.first + 0.5f) * bucketSize
                val cy = (bucket.second + 0.5f) * bucketSize
                S52SymbolManager.drawSymbol(canvas, SymbolId.HAZARD_CLUSTER, cx, cy, isNight, scale)
            }
        } else {
            for ((feature, style) in styled) {
                for (geo in feature.geometries) {
                    if (geo is S57Geometry.Point && tileBox.containsLatLon(geo.position.latitude, geo.position.longitude)) {
                        val x = tileBox.getPixXFromLatLon(geo.position.latitude, geo.position.longitude)
                        val y = tileBox.getPixYFromLatLon(geo.position.latitude, geo.position.longitude)
                        if (style.s52SymbolName != null && S52SymbolManager.drawS52NamedSymbol(canvas, style.s52SymbolName, x, y, isNight, scale, false, context)) {
                            // EB5-11: rendered from the S-52 Presentation
                            // Library .dai vector data.
                        } else if (style.symbolId != null) {
                            S52SymbolManager.drawSymbol(canvas, style.symbolId, x, y, isNight, scale)
                        }
                    }
                }
            }
        }
    }

    private fun getPathFromGeometry(geometry: S57Geometry, tileBox: RotatedTileBox): Path {
        val path = Path()
        when (geometry) {
            is S57Geometry.Line -> {
                var first = true
                for (p in geometry.nodes) {
                    val x = tileBox.getPixXFromLatLon(p.latitude, p.longitude)
                    val y = tileBox.getPixYFromLatLon(p.latitude, p.longitude)
                    if (first) {
                        path.moveTo(x, y)
                        first = false
                    } else {
                        path.lineTo(x, y)
                    }
                }
            }
            is S57Geometry.Area -> {
                for (boundary in geometry.boundaries) {
                    var first = true
                    for (p in boundary) {
                        val x = tileBox.getPixXFromLatLon(p.latitude, p.longitude)
                        val y = tileBox.getPixYFromLatLon(p.latitude, p.longitude)
                        if (first) {
                            path.moveTo(x, y)
                            first = false
                        } else {
                            path.lineTo(x, y)
                        }
                    }
                    path.close()
                }
            }
            else -> {}
        }
        return path
    }

    private fun drawLightSectorArc(
        canvas: Canvas,
        tileBox: RotatedTileBox,
        lat: Double,
        lon: Double,
        cx: Float,
        cy: Float,
        sectr1: Double,
        sectr2: Double,
        valnmr: Double,
        colourCode: String,
        isNight: Boolean
    ) {
        val rangeM = valnmr * 1852.0
        val northP = net.osmand.shared.util.KMapUtils.rhumbDestinationPoint(lat, lon, rangeM, 0.0)
        val northY = tileBox.getPixYFromLatLon(northP.latitude, northP.longitude)
        val radiusPx = abs(cy - northY).coerceIn(24f, 600f)

        // S-57 bearings are clockwise from true north.
        // Screen canvas angle: 0° is East (+X), 90° is South (+Y), 270° is North (-Y).
        val startAngle = (sectr1.toFloat() - 90f + 360f) % 360f
        var sweepAngle = (sectr2.toFloat() - sectr1.toFloat() + 360f) % 360f
        if (sweepAngle <= 0f) sweepAngle = 360f

        // S-57 COLOUR (attribute 75) is a comma-separated list of integer
        // codes 1-13 (Appendix A expected input: 1 white, 2 black, 3 red,
        // 4 green, 5 blue, 6 yellow, 7 grey, 8 brown, 9 amber, 10 violet,
        // 11 orange, 12 magenta, 13 pink). Match EXACT tokens, not
        // substrings (EB5-09): the old contains("3") read the valid pink
        // code "13" as red, so a pink sector light rendered red. A
        // multi-colour list (e.g. "3,4") renders by priority
        // red > green > yellow > white; codes outside this palette fall
        // back to white, consistent with the approximate S-52 palette
        // (EB5-11) that carries no pink/violet/orange/magenta fills.
        val colourTokens = colourCode.lowercase(Locale.US).split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val isRed = "3" in colourTokens
        val isGreen = "4" in colourTokens
        val isYellow = "6" in colourTokens
        
        if (isNight) {
            when {
                isRed -> {
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_25)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_primary)
                    sectorStrokePaint.pathEffect = null
                }
                isGreen -> {
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_crimson_pale_dim_15)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_secondary)
                    sectorStrokePaint.pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
                }
                isYellow -> {
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_data_dim_18)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_data)
                    sectorStrokePaint.pathEffect = DashPathEffect(floatArrayOf(16f, 6f, 4f, 6f), 0f)
                }
                else -> { // White
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_12)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_stroke)
                    sectorStrokePaint.pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
                }
            }
        } else {
            when {
                isRed -> {
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_red_dim_25)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_night_vision_primary)
                    sectorStrokePaint.pathEffect = null
                }
                isGreen -> {
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_race_green_dim_25)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_race_green)
                    sectorStrokePaint.pathEffect = null
                }
                isYellow -> {
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_day_amber_bright_dim_25)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_day_amber_bright)
                    sectorStrokePaint.pathEffect = DashPathEffect(floatArrayOf(14f, 6f), 0f)
                }
                else -> { // White
                    sectorFillPaint.color = ContextCompat.getColor(context, R.color.nautical_day_white_dim_20)
                    sectorStrokePaint.color = ContextCompat.getColor(context, R.color.nautical_day_white_dim_cc)
                    sectorStrokePaint.pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
                }
            }
        }

        sectorArcRect.set(cx - radiusPx, cy - radiusPx, cx + radiusPx, cy + radiusPx)

        sectorPath.reset()
        sectorPath.moveTo(cx, cy)
        sectorPath.arcTo(sectorArcRect, startAngle, sweepAngle)
        sectorPath.close()

        canvas.drawPath(sectorPath, sectorFillPaint)
        canvas.drawPath(sectorPath, sectorStrokePaint)
    }

    override fun destroyLayer() {
        super.destroyLayer()
        layerScope.cancel()
    }
}
