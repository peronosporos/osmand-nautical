package net.osmand.plus.plugins.nautical.ui

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import net.osmand.plus.R
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.plugins.nautical.engine.MarineState
import java.util.Locale

class NauticalEnvironmentWidgetView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr), INauticalHudHeader {

    private val humidityTxt: TextView
    private val pressureTxt: TextView
    private val waterTempTxt: TextView
    private val moonTxt: TextView
    private val sunTxt: TextView

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.nautical_environment_hud, this, true)
        humidityTxt = findViewById(R.id.env_humidity)
        pressureTxt = findViewById(R.id.env_pressure)
        waterTempTxt = findViewById(R.id.env_water_temp)
        moonTxt = findViewById(R.id.env_moon)
        sunTxt = findViewById(R.id.env_sun)
        
        setBackgroundResource(R.drawable.bg_nautical_hud_panel)
        val p = dpToPx()
        setPadding(p, p, p, p)
    }

    private var viewScope: kotlinx.coroutines.CoroutineScope? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post {
            if (isAttachedToWindow) {
                val act = (context as? MapActivity)
                viewScope?.cancel()
                val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
                viewScope = scope
                val broker = net.osmand.plus.plugins.nautical.NauticalPlugin.engine?.dataBroker
                if (broker != null) {
                    // Collection lives in the attach-scoped view scope: on
                    // detach it stops with the view, and on re-attach a
                    // fresh collector starts. Launching into the activity
                    // lifecycleScope instead would stack one collector per
                    // attach cycle and keep updating a detached view until
                    // the next activity pause.
                    scope.launch {
                        if (act != null) {
                            act.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                                broker.marineState.collect { state ->
                                    updateState(state)
                                    invalidate()
                                }
                            }
                        } else {
                            broker.marineState.collect { state ->
                                updateState(state)
                                invalidate()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        viewScope?.cancel()
        viewScope = null
    }

    fun updateState(state: MarineState) {
        // Absent sensors hide their row instead of fabricating "0%"
        // humidity or "0%" moon-phase readings.
        humidityTxt.isVisible = state.outsideHumidity != null
        humidityTxt.text = state.outsideHumidity?.let {
            context.getString(R.string.nautical_humidity_label, String.format(Locale.US, "%.0f%%", it * 100.0))
        } ?: context.getString(R.string.nautical_not_available)
        
        val (pVal, pUnit) = net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter.formatValue(context, (context.applicationContext as net.osmand.plus.OsmandApplication).settings, state.outsidePressure, "pressure")
        pressureTxt.text = context.getString(R.string.nautical_pressure_label, "$pVal $pUnit")

        val (tVal, tUnit) = net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter.formatValue(context, (context.applicationContext as net.osmand.plus.OsmandApplication).settings, state.waterTemperature, "temperature")
        waterTempTxt.text = context.getString(R.string.nautical_water_temp_label, "$tVal$tUnit")

        moonTxt.isVisible = state.moonPhase != null
        moonTxt.text = state.moonPhase?.let {
            context.getString(R.string.nautical_moon_phase_label, String.format(Locale.US, "%.0f%%", it * 100.0))
        } ?: context.getString(R.string.nautical_not_available)
        sunTxt.text = context.getString(R.string.nautical_sunlight_label, state.sunlightMode ?: context.getString(R.string.nautical_not_available))
        
        pressureTxt.visibility = if (state.outsidePressure != null) VISIBLE else GONE
        waterTempTxt.visibility = if (state.waterTemperature != null) VISIBLE else GONE
        invalidate()
    }

    override fun setCompactMode(enabled: Boolean) {
        // Implement if needed
    }

    override fun isEmergency(): Boolean = false

    private fun dpToPx(dp: Int = 8): Int = (dp * resources.displayMetrics.density).toInt()
}
