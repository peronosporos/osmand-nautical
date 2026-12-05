package net.osmand.plus.plugins.nautical

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.seconds
import net.osmand.data.RotatedTileBox
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.engine.NauticalSafetyManager
import net.osmand.plus.plugins.nautical.engine.SailingWorkflowState
import net.osmand.plus.plugins.nautical.engine.TrajectoryPoint
import net.osmand.plus.plugins.nautical.hazard.engine.SafetyCorridorChecker
import net.osmand.plus.plugins.nautical.hazard.engine.SafetyIssue
import net.osmand.plus.plugins.nautical.hazard.engine.Severity
import net.osmand.plus.plugins.nautical.s57.S57Object
import net.osmand.plus.plugins.nautical.s57.S57PrimitiveType
import net.osmand.plus.plugins.nautical.routing.model.Waypoint
import net.osmand.plus.views.layers.base.OsmandMapLayer
import java.util.Locale
import kotlin.math.*

class NauticalMapLayer(context: Context) : OsmandMapLayer(context), SharedPreferences.OnSharedPreferenceChangeListener {

    internal val app = context.applicationContext as OsmandApplication
    internal val safetyManager = NauticalSafetyManager.getInstance(app)
    private val wearOsManager = WearOsNauticalManager(context)
    private var lastKnownTileBox: RotatedTileBox? = null
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.MAGENTA
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val themedContext: Context get() = androidx.appcompat.view.ContextThemeWrapper(context, R.style.OsmandLightTheme)
    private val waypointIcon: Drawable? by lazy { androidx.appcompat.content.res.AppCompatResources.getDrawable(themedContext, R.drawable.ic_action_waypoint) }
    internal val lockIcon: Drawable? by lazy { androidx.appcompat.content.res.AppCompatResources.getDrawable(themedContext, R.drawable.ic_action_lock) }
    internal val anchorIcon: Drawable? by lazy { androidx.appcompat.content.res.AppCompatResources.getDrawable(themedContext, R.drawable.ic_action_anchor) }
    internal val buildingIcon: Drawable? by lazy { androidx.appcompat.content.res.AppCompatResources.getDrawable(themedContext, R.drawable.ic_action_building) }

    internal val projectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        alpha = 180
    }

    internal val cogPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
    }

    internal val cmgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Placeholder: color is re-resolved from NauticalColorResolver on every frame.
        color = Color.rgb(0, 255, 255)
        style = Paint.Style.STROKE
        alpha = 220
    }

    internal val currentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLUE
        style = Paint.Style.STROKE
    }

    internal val targetHeadingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Placeholder: color is re-resolved from NauticalColorResolver on every frame.
        color = Color.rgb(255, 165, 0)
        style = Paint.Style.STROKE
        alpha = 200
    }

    internal val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        style = Paint.Style.STROKE
        alpha = 140
    }

    internal val corridorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_corridor)
        style = Paint.Style.STROKE
        alpha = 60
        pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
    }

    internal val laylinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_layline)
        style = Paint.Style.STROKE
        alpha = 160
    }

    internal val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    internal val startLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_start_line)
        style = Paint.Style.STROKE
        strokeWidth = 5f
        pathEffect = DashPathEffect(floatArrayOf(15f, 10f), 0f)
    }

    internal val anchorZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED
        style = Paint.Style.STROKE
        alpha = 120
    }

    internal val backingVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_vector_stroke)
        style = Paint.Style.STROKE
        alpha = 180
    }

    internal val steeringWormPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_steering_worm)
        style = Paint.Style.STROKE
        alpha = 180
    }

    internal val isochronePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_isochrone)
        style = Paint.Style.STROKE
        strokeWidth = 2f
        alpha = 120
    }

    internal val polarPerformancePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    internal val warningPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    internal val warningBgPaint = Paint().apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_alert_bg)
        alpha = 220
    }

    internal val drPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_dr)
        style = Paint.Style.STROKE
        strokeWidth = 4f
        pathEffect = DashPathEffect(floatArrayOf(15f, 10f), 0f)
    }

    internal val polygonPath = Path()
    private val trajectoryPath = Path()
    private val localTrajectoryHistory = mutableListOf<TrajectoryPoint>()
    private var lastTrajectoryTime = 0L
    private var lastDrawTileBox: RotatedTileBox? = null
    
    private var trajectoryUpdateJob: Job? = null

    private val vesselProjections = NauticalVesselProjections(this, context)
    private val routeOverlays = NauticalRouteOverlays(this, context)
    private val statusIndicators = NauticalMapStatusIndicators(this, context)

    internal var cachedSafetyIssues: List<SafetyIssue> = emptyList()
    internal var hazardousSegmentsSet: Set<Int> = emptySet()
    internal var lastCheckedRoute: List<Pair<Double, Double>>? = null
    internal var lastCheckedVesselPos: Pair<Double, Double>? = null
    
    @Volatile
    internal var safetyCorridorChecker: SafetyCorridorChecker? = null

    internal val layerScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    internal var checkJob: Job? = null

    private val prefChangeListener = this

    override fun initLayer(view: net.osmand.plus.views.OsmandMapTileView) {
        super.initLayer(view)
        val app = context.applicationContext as OsmandApplication
        app.getSharedPreferences(net.osmand.plus.settings.backend.OsmandSettings.SHARED_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefChangeListener)

        trajectoryUpdateJob = layerScope.launch {
            while (isActive) {
                val engine = NauticalPlugin.engine
                if (engine != null) {
                    engine.trajectoryEventFlow.collect {
                        invalidateTrajectory()
                    }
                } else {
                    delay(2.seconds)
                }
            }
        }
    }

    private var lastRefreshTime = 0L
    private val minRefreshIntervalMs = 500L

    private fun requestThrottledMapRefresh() {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        if (pm?.isInteractive == false) return // Suppress if screen is off
        val mapActivity = view.mapActivity
        if (mapActivity == null || mapActivity.isActivityDestroyed || mapActivity.isFinishing) return // Suppress if map activity is not active
        val now = System.currentTimeMillis()
        if (now - lastRefreshTime >= minRefreshIntervalMs) {
            lastRefreshTime = now
            view.refreshMap()
        }
    }

    private fun invalidateTrajectory() {
        lastDrawTileBox = null
        requestThrottledMapRefresh()
    }

    override fun destroyLayer() {
        val app = context.applicationContext as OsmandApplication
        app.getSharedPreferences(net.osmand.plus.settings.backend.OsmandSettings.SHARED_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        layerScope.cancel()
        super.destroyLayer()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        val app = context.applicationContext as OsmandApplication
        val settings = app.settings
        val watchedKeys = setOf(
            settings.NAUTICAL_SHOW_TRAJECTORY.id,
            settings.NAUTICAL_TRAJECTORY_COLOR.id,
            settings.NAUTICAL_TRAJECTORY_THICKNESS.id,
            settings.NAUTICAL_SHOW_HEADING_LINE.id,
            settings.NAUTICAL_SHOW_COG_LINE.id,
            settings.NAUTICAL_SHOW_CMG_LINE.id,
            settings.NAUTICAL_SHOW_CURRENT_VECTOR.id,
            settings.NAUTICAL_LOOK_AHEAD_TIME.id,
            settings.NAUTICAL_DISPLAY_MODE.id,
            settings.NAUTICAL_VESSEL_DRAFT.id,
            settings.NAUTICAL_SAFETY_MARGIN.id,
            settings.NAUTICAL_CORRIDOR_WIDTH.id,
            settings.NAUTICAL_SAFETY_CORRIDOR_BUFFER.id
        )
        if (watchedKeys.contains(key)) {
            invalidateCache()
            requestThrottledMapRefresh()
        }
    }

    override fun drawInScreenPixels(): Boolean = true

    override fun onDraw(canvas: Canvas, tileBox: RotatedTileBox, settings: DrawSettings) {
        val app = context.applicationContext as OsmandApplication
        if (app.settings.APPLICATION_MODE.get() != net.osmand.plus.settings.backend.ApplicationMode.BOAT) {
            return
        }
        this.lastKnownTileBox = tileBox

        val engine = NauticalPlugin.engine ?: return
        val osmandSettings = app.settings
        val mode = osmandSettings.NAUTICAL_DISPLAY_MODE.get()
        val isSunlight = mode == net.osmand.plus.settings.enums.NauticalDisplayMode.SUNLIGHT
        val isWatch = wearOsManager.isWatchMode()
        val isAmbient = wearOsManager.isAmbientMode.value

        // Sunlight & Polarized Lens Adaptation
        // When using polarized sunglasses, colors can shift or disappear.
        // We use absolute contrast (Black/White) and thicker strokes to compensate.
        val density = context.resources.displayMetrics.density
        val watchScale = if (isWatch) 0.6f else 1.0f
        val strokeScale = (if (isSunlight) 2.5f else 1.0f) * watchScale

        if (isAmbient) {
            statusIndicators.drawAmbientMap(canvas, tileBox, engine, density)
            return
        }

        // Window-level ColorMatrixColorFilter handles scotopic rendering.
        // Maintain standard high-contrast colors for all states.
        trailPaint.color = if (isSunlight) Color.BLACK else osmandSettings.NAUTICAL_TRAJECTORY_COLOR.get()
        trailPaint.strokeWidth = osmandSettings.NAUTICAL_TRAJECTORY_THICKNESS.get() * density * strokeScale
        
        val primaryColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(context, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.PRIMARY)
        val secondaryColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(context, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.SECONDARY)
        val accentColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(context, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.ACCENT)
        val okColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(context, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.STATUS_OK)
        val warningColor = net.osmand.plus.plugins.nautical.ui.NauticalColorResolver.getColor(context, net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor.STATUS_WARNING)

        projectionPaint.color = primaryColor
        projectionPaint.strokeWidth = 6f * density * strokeScale
        projectionPaint.alpha = if (isSunlight) 255 else 180
        projectionPaint.pathEffect = DashPathEffect(floatArrayOf(30f * density, 15f * density), 0f)
        
        cogPaint.color = okColor
        cogPaint.strokeWidth = 5f * density * strokeScale
        cogPaint.pathEffect = DashPathEffect(floatArrayOf(20f * density, 10f * density), 0f)

        cmgPaint.color = accentColor
        cmgPaint.strokeWidth = 6f * density * strokeScale
        cmgPaint.pathEffect = null
        
        currentPaint.color = secondaryColor
        currentPaint.strokeWidth = 3f * density * strokeScale
        currentPaint.pathEffect = DashPathEffect(floatArrayOf(10f * density, 5f * density), 0f)
        
        targetHeadingPaint.color = warningColor
        targetHeadingPaint.strokeWidth = 5f * density * strokeScale
        targetHeadingPaint.alpha = 255
        targetHeadingPaint.pathEffect = DashPathEffect(floatArrayOf(25f * density, 15f * density), 0f)
        
        routePaint.color = if (isSunlight) Color.BLACK else warningColor
        routePaint.strokeWidth = 6f * density * strokeScale
        routePaint.pathEffect = DashPathEffect(floatArrayOf(30f * density, 20f * density), 0f)

        laylinePaint.strokeWidth = 4f * density * strokeScale
        laylinePaint.pathEffect = DashPathEffect(floatArrayOf(40f * density, 20f * density), 0f)

        pinPaint.textSize = 40f * density
        anchorZonePaint.strokeWidth = 4f * density * strokeScale
        backingVectorPaint.strokeWidth = 5f * density * strokeScale
        backingVectorPaint.pathEffect = DashPathEffect(floatArrayOf(20f * density, 20f * density), 0f)
        steeringWormPaint.strokeWidth = 6f * density * strokeScale
        warningPaint.textSize = 60f * density

        if (osmandSettings.NAUTICAL_SHOW_TRAJECTORY.get()) {
            val lastTb = lastDrawTileBox
            val tileBoxChanged = (lastTb == null) || (lastTb.zoom != tileBox.zoom) || 
                (abs(lastTb.rotate - tileBox.rotate) > 0.01f) ||
                (abs(lastTb.center31X - tileBox.center31X) > 1) ||
                (abs(lastTb.center31Y - tileBox.center31Y) > 1)
            
            val engine = NauticalPlugin.engine
            if (engine != null) {
                // Task: Efficiently sync trajectory from engine only when updated
                val engineLatestTime = engine.getCurrentState().timestamps["navigation.position"] ?: 0L
                if (engineLatestTime > lastTrajectoryTime) {
                    engine.copyTrajectoryTo(localTrajectoryHistory)
                    lastTrajectoryTime = engineLatestTime
                    trajectoryPath.reset() // Force rebuild on next draw
                }
            }

            if (tileBoxChanged || trajectoryPath.isEmpty) {
                trajectoryPath.reset()
                if (localTrajectoryHistory.size >= 2) {
                    val bounds = tileBox.latLonBounds
                    val padding = 0.1
                    val culledTop = bounds.top + bounds.height() * padding
                    val culledBottom = bounds.bottom - bounds.height() * padding
                    val left = bounds.left - bounds.width() * padding
                    val right = bounds.right + bounds.width() * padding
                    val isDatelineCrossed = left > right

                    var first = true
                    for (i in localTrajectoryHistory.indices) {
                        val pt = localTrajectoryHistory[i]
                        val lat = pt.lat
                        val lon = pt.lon
                        
                        val isVisible = lat in culledBottom..culledTop && 
                            if (isDatelineCrossed) (lon >= left || lon <= right) else (lon in left..right)

                        if (isVisible || i == 0 || i == localTrajectoryHistory.size - 1) {
                            val x = tileBox.getPixXFromLatLon(lat, lon)
                            val y = tileBox.getPixYFromLatLon(lat, lon)
                            if (first) {
                                trajectoryPath.moveTo(x, y)
                                first = false
                            } else {
                                trajectoryPath.lineTo(x, y)
                            }
                        }
                    }
                }
                lastDrawTileBox = tileBox
            }
            
            if (!trajectoryPath.isEmpty) {
                trailPaint.alpha = 200
                canvas.drawPath(trajectoryPath, trailPaint)
            }
        }

        val plugin = NauticalPlugin.getInstance()
        if (engine.isFollowingRoute) {
            val workflow = plugin?.workflowEngine?.currentWorkflow?.value ?: SailingWorkflowState.TACTICAL_PASSAGE
            val isCloseQuarters = workflow == SailingWorkflowState.CLOSE_QUARTERS
            
            routeOverlays.drawNavigationPath(canvas, tileBox, engine, isCloseQuarters)
            engine.getNextWaypoint()?.let { nextPoint ->
                val x = tileBox.getPixXFromLatLon(nextPoint.first, nextPoint.second)
                val y = tileBox.getPixYFromLatLon(nextPoint.first, nextPoint.second)

                waypointIcon?.let {
                    val iconSize = (20 * density).toInt()
                    it.setBounds(x.toInt() - iconSize, y.toInt() - iconSize, x.toInt() + iconSize, y.toInt() + iconSize)
                    it.setTintList(null)
                    it.alpha = if (isCloseQuarters) 120 else 255
                    it.draw(canvas)
                } ?: run {
                    val oldColor = trailPaint.color
                    val oldStyle = trailPaint.style
                    trailPaint.color = ContextCompat.getColor(context, R.color.nautical_map_icon_alert)
                    trailPaint.style = Paint.Style.FILL
                    val oldAlpha = trailPaint.alpha
                    if (isCloseQuarters) trailPaint.alpha = 120
                    canvas.drawCircle(x, y, 20f, trailPaint)
                    trailPaint.alpha = oldAlpha
                    trailPaint.style = oldStyle
                    trailPaint.color = oldColor
                }
            }
        }

        if (plugin?.isConnectionLostAlertActive == true) {
            statusIndicators.drawConnectionWarning(canvas)
        }

        val state = engine.getCurrentState()
        if (state.isDeadReckoning && osmandSettings.NAUTICAL_SHOW_DEAD_RECKONING.get() && osmandSettings.NAUTICAL_DR_START_TIME.get() != 0L && state.latitude != null && state.longitude != null) {
            val drX = tileBox.getPixXFromLatLon(state.latitude, state.longitude)
            val drY = tileBox.getPixYFromLatLon(state.latitude, state.longitude)
            statusIndicators.drawDrIndicator(canvas, drX, drY, isSunlight)
        }

        if (state.isochrones.isNotEmpty() && osmandSettings.NAUTICAL_SHOW_ISOCHRONES.get()) {
            routeOverlays.drawIsochrones(canvas, tileBox, state.isochrones)
        }
        if (state.polarTargetSpeed != null) {
            routeOverlays.drawPolarPerformance(canvas, tileBox, state, density)
        }

        vesselProjections.drawVesselProjections(canvas, tileBox, engine, osmandSettings, isSunlight)
    }

    internal val slipAnglePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val density = context.resources.displayMetrics.density
        color = ContextCompat.getColor(context, R.color.nautical_map_slip_angle)
        strokeWidth = 4f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f * density, 10f * density), 0f)
        alpha = 180
    }

    internal val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.nautical_map_text)
        textSize = 32f
        textAlign = Paint.Align.CENTER
        setShadowLayer(5f, 0f, 0f, ContextCompat.getColor(context, R.color.nautical_map_text_shadow))
    }

    internal fun getPixelsPerMeter(tileBox: RotatedTileBox, lat: Double, lon: Double): Float {
        val px = tileBox.getPixXFromLatLon(lat, lon)
        val py = tileBox.getPixYFromLatLon(lat, lon)
        val latStep = 0.0001 
        val p2x = tileBox.getPixXFromLatLon(lat + latStep, lon)
        val p2y = tileBox.getPixYFromLatLon(lat + latStep, lon)
        val pxDist = sqrt((p2x - px).toDouble().pow(2.0) + (p2y - py).toDouble().pow(2.0))
        val meterDist = net.osmand.util.MapUtils.getDistance(lat, lon, lat + latStep, lon)
        return if (meterDist > 0) (pxDist / meterDist).toFloat() else 0f
    }

    fun getTileBox(): RotatedTileBox? = lastKnownTileBox

    override fun onSingleTap(point: PointF, tileBox: RotatedTileBox): Boolean {
        if (NauticalPlugin.getInstance() == null) return false
        val activity = view.mapActivity ?: return false
        val arbitrator = net.osmand.plus.plugins.nautical.ui.NauticalTouchArbitrator(activity)
        return arbitrator.handleTouch(point.x, point.y)
    }

    override fun onLongPressEvent(point: PointF, tileBox: RotatedTileBox): Boolean {
        if (NauticalPlugin.getInstance() == null) return false
        val activity = view.mapActivity ?: return false
        val arbitrator = net.osmand.plus.plugins.nautical.ui.NauticalTouchArbitrator(activity)
        return arbitrator.handleTouch(point.x, point.y)
    }

    fun invalidateCache() = synchronized(this) {
        checkJob?.cancel()
        cachedSafetyIssues = emptyList()
        lastCheckedRoute = null
        lastCheckedVesselPos = null
        safetyCorridorChecker = null
        lastDrawTileBox = null
    }

}
