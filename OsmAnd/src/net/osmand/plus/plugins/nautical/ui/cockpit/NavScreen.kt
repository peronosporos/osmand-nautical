package net.osmand.plus.plugins.nautical.ui.cockpit

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.MarineState
import net.osmand.plus.plugins.nautical.engine.isGpsStale
import net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter
import net.osmand.plus.utils.OsmAndFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Nav page of the Cockpit shell: active waypoint name, cross-track error,
 * distance/bearing to the waypoint and time-to-waypoint — the steering
 * essentials without the map chrome.
 */
class NavScreen(private val app: OsmandApplication) : CockpitScreen {

    override val paneId: CockpitScreenId = CockpitScreenId.NAV

    private var scope: CoroutineScope? = null

    private lateinit var waypointValue: TextView
    private lateinit var xteValue: TextView
    private lateinit var distValue: TextView
    private lateinit var etaValue: TextView

    // Kept so the render pass can reset the colour after a stale-GPS episode.
    private var accentColor = 0

    override fun onCreateView(context: Context, parent: ViewGroup): View {
        val night = CockpitScreenTheme.isDark(app)
        val bg = if (night) ContextCompat.getColor(app, R.color.nautical_cockpit_night_bg) else ContextCompat.getColor(app, R.color.nautical_cockpit_day_bg)
        val fg = if (night) ContextCompat.getColor(app, R.color.nautical_cockpit_night_fg) else ContextCompat.getColor(app, R.color.nautical_cockpit_day_fg)
        val accent = if (night) ContextCompat.getColor(app, R.color.nautical_cockpit_night_accent) else ContextCompat.getColor(app, R.color.nautical_cockpit_day_accent)
        accentColor = accent

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(16))
            setBackgroundColor(bg)
        }

        fun label(textRes: Int): TextView = TextView(context).apply {
            setText(textRes)
            setTextColor(fg)
            alpha = 0.7f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }

        fun value(sizeSp: Float, color: Int): TextView = TextView(context).apply {
            text = app.getString(R.string.nautical_cockpit_value_pending)
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = Typeface.DEFAULT_BOLD
        }

        waypointValue = value(24f, fg)
        xteValue = value(40f, accent)
        distValue = value(32f, accent)
        etaValue = value(24f, fg)

        column.addView(label(R.string.nautical_cockpit_nav_waypoint))
        column.addView(waypointValue)
        column.addView(label(R.string.nautical_cockpit_nav_xte))
        column.addView(xteValue)
        column.addView(label(R.string.nautical_cockpit_nav_distance))
        column.addView(distValue)
        column.addView(label(R.string.nautical_cockpit_nav_eta))
        column.addView(etaValue)

        return column
    }

    override fun onStart() {
        scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        // EB17-02: bind through NauticalPlugin.engineFlow instead of capturing
        // the nullable engine once, so a pane opened before the first
        // connection re-binds when the engine appears (and on engine
        // re-creation), instead of staying dead until a pane switch.
        scope?.launch {
            NauticalPlugin.engineFlow.collectLatest { engine ->
                if (engine == null) return@collectLatest
                launch { engine.marineStateFlow.collect { state -> render(state) } }
            }
        }
    }

    override fun onStop() {
        scope?.cancel()
        scope = null
    }

    private fun render(state: MarineState) {
        val waypoint = state.activeWaypointName ?: state.activeWaypointPosition?.let {
            String.format(Locale.US, "%.4f, %.4f", it.latitude, it.longitude)
        }
        waypointValue.text = waypoint
            ?: app.getString(R.string.nautical_cockpit_nav_no_route)

        val xte = state.crossTrackError
        // EB17-03: XTE is a lateral distance in meters (MarineState). It is
        // formatted with the converter's distance authority
        // (OsmAndFormatter.getFormattedDistanceValue, the same formatter as
        // SignalKUnitConverter.formatValue's distance branch) so it follows
        // the user's distance units; formatValue itself cannot be used here
        // because its angle heuristic keys on "course" inside
        // "navigation.courseRhumbline.crossTrackError" and would render
        // degrees. The sign keeps the port/starboard convention.
        xteValue.text = xte?.let {
            val fv = OsmAndFormatter.getFormattedDistanceValue(abs(it).toFloat(), app)
            (if (it < 0) "-" else "+") + fv.value + " " + fv.unit
        } ?: app.getString(R.string.nautical_cockpit_value_pending)

        val position = state.activeWaypointPosition
        val lat = state.latitude
        val lon = state.longitude
        if (position != null && lat != null && lon != null) {
            val distNm = SignalKUnitConverter.metersToNm(
                net.osmand.util.MapUtils.getDistance(lat, lon, position.latitude, position.longitude)
            )
            val bearing = initialBearingDeg(lat, lon, position.latitude, position.longitude)
            var text = app.getString(R.string.nautical_fmt_nm1, distNm) + " / " + String.format(Locale.US, "%.0f°", bearing)
            if (state.isGpsStale()) {
                text = "$text (${app.getString(R.string.nautical_cockpit_stale)})"
                distValue.setTextColor(if (CockpitScreenTheme.isDark(app)) ContextCompat.getColor(app, R.color.nautical_cockpit_night_stale) else ContextCompat.getColor(app, R.color.nautical_cockpit_day_stale))
            } else {
                // Reset the amber "stale" tint once GPS is fresh again.
                distValue.setTextColor(accentColor)
            }
            distValue.text = text
        } else {
            distValue.text = app.getString(R.string.nautical_cockpit_value_pending)
        }

        val seconds = state.timeToWaypoint
        etaValue.text = if (seconds == null || seconds <= 0.0) {
            app.getString(R.string.nautical_cockpit_value_pending)
        } else {
            formatDuration(seconds)
        }
    }

    private fun formatDuration(seconds: Double): String {
        val totalMin = (seconds / 60.0).toLong()
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) {
            String.format(Locale.US, "%dh %02dm", h, m)
        } else {
            String.format(Locale.US, "%dm", m)
        }
    }

    /** Great-circle initial bearing from vessel to target, degrees [0, 360). */
    private fun initialBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun dp(v: Int): Int = (v * app.resources.displayMetrics.density).toInt()
}
