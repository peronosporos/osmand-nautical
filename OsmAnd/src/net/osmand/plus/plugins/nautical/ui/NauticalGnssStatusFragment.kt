package net.osmand.plus.plugins.nautical.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R
import net.osmand.plus.base.BaseOsmAndFragment
import androidx.core.content.ContextCompat
import net.osmand.plus.plugins.nautical.NauticalPlugin
import java.util.Locale

/**
 * GNSS feed quality card: update rate, dropout count and fix age.
 *
 * EB2-04 honesty notes:
 * - All elapsed-time math runs on SystemClock.elapsedRealtime() (monotonic):
 *   wall-clock jumps (NTP corrections, manual time changes) previously moved
 *   the rate window, the dropout gap test and the age reading.
 * - state.timestamps values stay in the wall-clock domain (parsed Signal K
 *   timestamps); posTs is used only as an update-identity change detector.
 *   The first sighting of a session calibrates the elapsed-domain baseline
 *   from the fix's wall-clock age, clamped at 0 when the fix predates this
 *   boot (the elapsed domain cannot express it; the age then reads as the
 *   since-boot lower bound).
 * - A dropout is more than [DROPOUT_GAP_MS] of elapsed time between two
 *   observed position-timestamp changes (threshold matches
 *   SignalKDiagnosticsTracker.DROPOUT_GAP_MS).
 * - Counters cover the current screen session: posDropouts and the last
 *   posHzRate survive instance re-creation via onSaveInstanceState (parity
 *   with SignalKDiagnosticsFragment); timing baselines are NOT restored, so
 *   a restored session recalibrates and never counts the restore gap as a
 *   dropout (same semantics as SignalKDiagnosticsTracker.restore()).
 */
class NauticalGnssStatusFragment : BaseOsmAndFragment() {

    private var posUpdateCount = 0
    private var lastPosTs = 0L
    private var posDropouts = 0
    private var lastSampleElapsedMs = 0L
    private var posHzRate = 0.0
    private var lastPosChangeElapsedMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            posDropouts = savedInstanceState.getInt(KEY_POS_DROPOUTS, 0)
            posHzRate = savedInstanceState.getDouble(KEY_POS_HZ_RATE, 0.0)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_POS_DROPOUTS, posDropouts)
        outState.putDouble(KEY_POS_HZ_RATE, posHzRate)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = themedInflater.inflate(R.layout.fragment_nautical_technical_stats, container, false)
        
        viewLifecycleOwner.lifecycleScope.launch {
            // EB17-02 family ride-along: bind through engineFlow instead of
            // capturing the nullable engine once per view, so a fragment
            // shown before the first connection starts rendering when the
            // engine appears (and re-binds on engine re-creation) instead of
            // staying blank for the view's lifetime.
            NauticalPlugin.engineFlow.collectLatest { engine ->
                if (engine == null) return@collectLatest
                engine.marineStateFlow.collectLatest { state ->
                    updateMetrics(state)
                    updateView(view, state)
                }
            }
        }
        
        return view
    }

    private fun updateMetrics(state: net.osmand.plus.plugins.nautical.engine.MarineState) {
        val elapsedNow = SystemClock.elapsedRealtime()
        val posTs = state.timestamps["navigation.position"] ?: 0L
        if (posTs != 0L && posTs != lastPosTs) {
            if (lastPosTs != 0L && lastPosChangeElapsedMs > 0L &&
                (elapsedNow - lastPosChangeElapsedMs) > DROPOUT_GAP_MS) {
                posDropouts++
            }
            if (lastPosTs == 0L) {
                // First sighting this session: calibrate the elapsed baseline
                // from the fix's wall-clock age so the first age reading is
                // honest (see class KDoc for the pre-boot clamp).
                val wallAgeMs = (System.currentTimeMillis() - posTs).coerceAtLeast(0L)
                lastPosChangeElapsedMs = (elapsedNow - wallAgeMs).coerceAtLeast(0L)
            } else {
                lastPosChangeElapsedMs = elapsedNow
            }
            posUpdateCount++
            lastPosTs = posTs
        }

        if (lastSampleElapsedMs == 0L) {
            lastSampleElapsedMs = elapsedNow
            return
        }
        val dt = (elapsedNow - lastSampleElapsedMs) / 1000.0
        if (dt >= MIN_SAMPLE_SEC) {
            posHzRate = posUpdateCount / dt
            posUpdateCount = 0
            lastSampleElapsedMs = elapsedNow
        }
    }

    private fun updateView(root: View, state: net.osmand.plus.plugins.nautical.engine.MarineState) {
        val isNightVision = NauticalPlugin.isNightVision(app)
        if (isNightVision) {
            root.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_bg))
            root.findViewById<View>(R.id.stats_container)?.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_bg))
        }

        val title = root.findViewById<TextView>(R.id.txt_vessel_title)
        title?.text = getString(R.string.nautical_gnss_quality)
        if (isNightVision) {
            title?.setTextColor(ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_primary))
        }
        
        val gnss = state.gnss ?: net.osmand.plus.plugins.nautical.engine.GnssState()
        val ageSec = if (lastPosTs != 0L) {
            ((SystemClock.elapsedRealtime() - lastPosChangeElapsedMs) / 1000.0).coerceAtLeast(0.0)
        } else -1.0
        val isStale = ageSec < 0 || ageSec > STALE_AGE_SEC

        val naStr = getString(R.string.nautical_not_available)
        val ageStr = if (ageSec >= 0) String.format(Locale.US, "%.1fs", ageSec) else naStr
        val rateStr = String.format(Locale.US, "%.1f Hz", posHzRate)
        
        val grid = root.findViewById<View?>(R.id.grid_identity)
        fillCell(grid, 11, R.drawable.ic_action_device_location, getString(R.string.nautical_gnss_method), gnss.method ?: naStr, isNightVision, false)
        fillCell(grid, 12, R.drawable.ic_action_info, getString(R.string.nautical_gnss_satellites), (gnss.satellites ?: 0).toString(), isNightVision, false)
        fillCell(grid, 13, R.drawable.ic_action_info, getString(R.string.nautical_gnss_integrity), gnss.integrity ?: naStr, isNightVision, false)
        fillCell(grid, 21, R.drawable.ic_action_settings, getString(R.string.nautical_gnss_hdop) + " / " + getString(R.string.nautical_gnss_vdop), "${gnss.horizontalDilution ?: "--"}/${gnss.verticalDilution ?: "--"}", isNightVision, false)
        fillCell(grid, 22, R.drawable.ic_action_speed, getString(R.string.nautical_gnss_rate_drops), "$rateStr ($posDropouts)", isNightVision, false)
        fillCell(grid, 23, R.drawable.ic_action_time, getString(R.string.nautical_gnss_age), ageStr, isNightVision, isStale)

        // Hide other grids as we reuse the stats layout
        root.findViewById<View>(R.id.grid_systems)?.visibility = View.GONE
        root.findViewById<View>(R.id.grid_power)?.visibility = View.GONE
        root.findViewById<View>(R.id.grid_environment)?.visibility = View.GONE
        root.findViewById<View>(R.id.header_rigging)?.visibility = View.GONE
        root.findViewById<View>(R.id.grid_rigging)?.visibility = View.GONE
        root.findViewById<View>(R.id.header_pypilot)?.visibility = View.GONE
        root.findViewById<View>(R.id.grid_pypilot)?.visibility = View.GONE
    }

    private fun fillCell(
        root: View?,
        cellIdx: Int,
        iconId: Int,
        label: String,
        value: String,
        isNightVision: Boolean,
        isStale: Boolean
    ) {
        if (root == null) return
        val icon: ImageView? = when(cellIdx) {
            11 -> root.findViewById(R.id.img_icon_1_1)
            12 -> root.findViewById(R.id.img_icon_1_2)
            13 -> root.findViewById(R.id.img_icon_1_3)
            21 -> root.findViewById(R.id.img_icon_2_1)
            22 -> root.findViewById(R.id.img_icon_2_2)
            23 -> root.findViewById(R.id.img_icon_2_3)
            else -> null
        }
        val lbl: TextView? = when(cellIdx) {
            11 -> root.findViewById(R.id.txt_label_1_1)
            12 -> root.findViewById(R.id.txt_label_1_2)
            13 -> root.findViewById(R.id.txt_label_1_3)
            21 -> root.findViewById(R.id.txt_label_2_1)
            22 -> root.findViewById(R.id.txt_label_2_2)
            23 -> root.findViewById(R.id.txt_label_2_3)
            else -> null
        }
        val valTxt: TextView? = when(cellIdx) {
            11 -> root.findViewById(R.id.txt_value_1_1)
            12 -> root.findViewById(R.id.txt_value_1_2)
            13 -> root.findViewById(R.id.txt_value_1_3)
            21 -> root.findViewById(R.id.txt_value_2_1)
            22 -> root.findViewById(R.id.txt_value_2_2)
            23 -> root.findViewById(R.id.txt_value_2_3)
            else -> null
        }

        icon?.setImageResource(iconId)
        lbl?.text = label
        valTxt?.text = value

        if (isNightVision) {
            val primary = ContextCompat.getColor(root.context, R.color.nautical_night_vision_primary)
            val muted = ContextCompat.getColor(root.context, R.color.nautical_night_vision_muted)
            icon?.setColorFilter(if (isStale) muted else primary)
            lbl?.setTextColor(ContextCompat.getColor(root.context, R.color.nautical_night_vision_data))
            valTxt?.setTextColor(if (isStale) muted else primary)
        }
    }

    companion object {
        /** Same threshold as SignalKDiagnosticsTracker.DROPOUT_GAP_MS. */
        private const val DROPOUT_GAP_MS = 3000L
        private const val MIN_SAMPLE_SEC = 1.0
        /** Same threshold as SignalKDiagnosticsTracker.STALE_AGE_SEC. */
        private const val STALE_AGE_SEC = 5.0
        private const val KEY_POS_DROPOUTS = "nautical_gnss_pos_dropouts"
        private const val KEY_POS_HZ_RATE = "nautical_gnss_pos_hz_rate"
    }
}
