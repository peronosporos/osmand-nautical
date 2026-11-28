package net.osmand.plus.plugins.nautical.mob.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.mob.viewmodel.MobUiState
import net.osmand.plus.plugins.nautical.mob.viewmodel.MobViewModel
import net.osmand.plus.plugins.nautical.ui.INauticalHudHeader
import net.osmand.plus.utils.AndroidUtils
import java.util.concurrent.TimeUnit
import net.osmand.plus.plugins.nautical.ui.showWithNightTreatment

/**
 * High-visibility emergency header for MOB scenarios.
 * Displays real-time metrics and safety-interlocked controls.
 */
class MobEmergencyHeaderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), INauticalHudHeader {

    private val distanceView: TextView
    private val bearingView: TextView
    private val etaView: TextView
    private val silenceButton: Button
    private val cancelMobButton: Button
    private val heaveToButton: Button
    private val motorReturnButton: Button
    private val holdHeadingButton: Button
    private val sarPatternsButton: Button
    private val maneuversButton: Button
    private val mobIcon: android.widget.ImageView
    private val cancelProgressBar: android.widget.ProgressBar
    private val mobTitle: TextView
    private val mobContainer: android.widget.LinearLayout

    private var viewModel: MobViewModel? = null
    private val handler = Handler(Looper.getMainLooper())
    private var cancelRunnable: Runnable? = null
    private var progressStartTime: Long = 0
    private val progressUpdateRunnable = object : Runnable {
        override fun run() {
            if (progressStartTime > 0) {
                val elapsed = System.currentTimeMillis() - progressStartTime
                cancelProgressBar.progress = elapsed.toInt()
                if (elapsed < 2000) {
                    handler.postDelayed(this, 50)
                }
            }
        }
    }

    init {
        LayoutInflater.from(context).inflate(R.layout.mob_emergency_hud, this, true)
        
        distanceView = findViewById(R.id.mob_distance)
        bearingView = findViewById(R.id.mob_bearing)
        etaView = findViewById(R.id.mob_eta)
        silenceButton = findViewById(R.id.btn_silence)
        cancelMobButton = findViewById(R.id.btn_cancel_mob)
        heaveToButton = findViewById(R.id.btn_heave_to)
        motorReturnButton = findViewById(R.id.btn_motor_return)
        holdHeadingButton = findViewById(R.id.btn_hold_heading)
        sarPatternsButton = findViewById(R.id.btn_mob_sar_patterns)
        maneuversButton = findViewById(R.id.btn_mob_maneuvers)
        mobIcon = findViewById(R.id.mob_icon)
        cancelProgressBar = findViewById(R.id.cancel_progress)
        mobTitle = findViewById(R.id.mob_title)
        mobContainer = findViewById(R.id.mob_hud_container)

        setupListeners()
        isVisible = false
    }

    override fun setCompactMode(enabled: Boolean) {
        etaView.isVisible = !enabled
        val p = if (enabled) 4f else 12f
        val px = AndroidUtils.dpToPx(context, p)
        setPadding(px, px, px, px)
    }

    fun setViewModel(vm: MobViewModel) {
        this.viewModel = vm
    }

    private fun setupListeners() {
        silenceButton.setOnClickListener {
            viewModel?.silenceAlarm()
        }

        heaveToButton.setOnClickListener { viewModel?.requestHeaveTo() }
        motorReturnButton.setOnClickListener { viewModel?.requestMotorReturn() }
        holdHeadingButton.setOnClickListener { viewModel?.requestHoldHeading() }

        sarPatternsButton.setOnClickListener {
            val fm = (context as? androidx.fragment.app.FragmentActivity)?.supportFragmentManager
            if (fm != null && !fm.isStateSaved) {
                net.osmand.plus.plugins.nautical.ui.NauticalSarConfigDialog.newInstance(true)
                    .show(fm, "SarConfig")
            }
        }

        maneuversButton.setOnClickListener {
            showManeuversMenu()
        }

        // Long-press logic for CANCEL MOB (2 seconds) for safety
        // Single-tap allowed if already RESOLVED
        cancelMobButton.setOnTouchListener { v, event ->
            val currentState = viewModel?.uiState?.value?.state
            if (currentState == net.osmand.plus.plugins.nautical.mob.engine.MobState.RESOLVED) {
                if (event.action == MotionEvent.ACTION_UP) {
                    viewModel?.clearMob()
                    v.performClick()
                }
                return@setOnTouchListener true
            }

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    progressStartTime = System.currentTimeMillis()
                    cancelProgressBar.isVisible = true
                    cancelProgressBar.progress = 0
                    handler.post(progressUpdateRunnable)
                    
                    cancelRunnable = Runnable {
                        viewModel?.clearMob()
                        cancelProgressBar.isVisible = false
                        progressStartTime = 0
                    }
                    handler.postDelayed(cancelRunnable!!, 2000)
                    v.isPressed = true
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelRunnable?.let { handler.removeCallbacks(it) }
                    handler.removeCallbacks(progressUpdateRunnable)
                    cancelProgressBar.isVisible = false
                    progressStartTime = 0
                    v.isPressed = false
                    true
                }
                else -> false
            }
        }
    }

    private fun showManeuversMenu() {
        val options = arrayOf<CharSequence>(
            context.getString(R.string.nautical_anderson_turn),
            context.getString(R.string.nautical_williamson_turn),
            context.getString(R.string.nautical_scharnow_turn)
        )

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.nautical_sar_maneuvers)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> viewModel?.requestAndersonTurn()
                    1 -> viewModel?.requestWilliamsonTurn()
                    2 -> viewModel?.requestScharnowTurn()
                }
            }
            .showWithNightTreatment()
    }

    fun updateState(state: MobUiState) {
        isVisible = state.isMobActive || state.state == net.osmand.plus.plugins.nautical.mob.engine.MobState.RESOLVED
        
        if (!isVisible) return

        val app = context.applicationContext as net.osmand.plus.OsmandApplication
        val settings = app.settings

        val isNight = net.osmand.plus.plugins.nautical.NauticalPlugin.isNightVision(app)
        applyNightVisionTheme(isNight)

        // Absent sensor data degrades to an explicit localized n/a instead of
        // silently keeping the previous value on an emergency screen.
        val na = context.getString(R.string.nautical_not_available)
        distanceView.text = state.distanceMeters?.let {
            val (v, u) = net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter.formatValue(context, settings, it, "distance")
            "$v $u"
        } ?: na

        bearingView.text = state.bearingDegrees?.let {
            val (v, u) = net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter.formatValue(context, settings, it, "angle")
            "$v$u"
        } ?: na

        etaView.text = state.etaSeconds?.let {
            if (it.isInfinite()) {
                "--:--"
            } else {
                val mins = TimeUnit.SECONDS.toMinutes(it.toLong())
                val secs = it.toLong() % 60
                String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
            }
        } ?: na

        // If RESOLVED, change text or style?
        if (state.state == net.osmand.plus.plugins.nautical.mob.engine.MobState.RESOLVED) {
            cancelMobButton.text = context.getString(R.string.nautical_ack_clear)
            // RESOLVED clears with a single tap: announce the button as-is.
            cancelMobButton.contentDescription = null
            silenceButton.isVisible = false
            findViewById<android.view.View?>(R.id.mob_tactical_buttons)?.isVisible = false
        } else {
            cancelMobButton.setText(R.string.mob_btn_cancel)
            cancelMobButton.contentDescription =
                context.getString(R.string.nautical_a11y_hold_to_cancel_mob)
            silenceButton.isVisible = true
            
            val tacticalContainer = findViewById<android.view.View?>(R.id.mob_tactical_buttons)
            tacticalContainer?.isVisible = true
            
            motorReturnButton.isEnabled = state.isMotoring
            heaveToButton.isEnabled = !state.isMotoring
            
            // Visual hint for Heave-To optimization
            if (!state.isMotoring && !state.isUpwind) {
                heaveToButton.alpha = 0.7f
                // We could add a warning icon here if desired
            } else {
                heaveToButton.alpha = 1.0f
            }
        }
    }

    override fun applyNightVision(enabled: Boolean) {
        applyNightVisionTheme(enabled)
    }

    private fun applyNightVisionTheme(enabled: Boolean) {
        if (enabled) {
            mobContainer?.setBackgroundColor(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_night_vision_bg)
            )
            mobIcon.setColorFilter(0xFFFF1744.toInt())
            mobTitle?.setTextColor(0xFFFF1744.toInt())
            distanceView.setTextColor(0xFFFF1744.toInt())
            bearingView.setTextColor(0xFFFF1744.toInt())
            etaView.setTextColor(0xFFFF1744.toInt())
            // Monochromatic red discipline: teal/indigo/green/orange panels
            // would blast the helmsman's night adaptation mid-emergency.
            val nightBg = androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_night_btn_bg)
            with(android.content.res.ColorStateList.valueOf(nightBg)) {
                for (btn in arrayOf(silenceButton, cancelMobButton, heaveToButton, motorReturnButton,
                    holdHeadingButton, sarPatternsButton, maneuversButton)) {
                    btn.backgroundTintList = this
                    btn.setTextColor(android.graphics.Color.WHITE)
                }
            }
        } else {
            mobContainer?.setBackgroundColor(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_header_bg)
            )
            mobIcon.setColorFilter(android.graphics.Color.WHITE)
            mobTitle?.setTextColor(android.graphics.Color.WHITE)
            distanceView.setTextColor(android.graphics.Color.WHITE)
            bearingView.setTextColor(android.graphics.Color.WHITE)
            etaView.setTextColor(android.graphics.Color.WHITE)
            val orange = androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_silence)
            silenceButton.backgroundTintList = android.content.res.ColorStateList.valueOf(orange)
            silenceButton.setTextColor(android.graphics.Color.WHITE)
            cancelMobButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_cancel)
            )
            cancelMobButton.setTextColor(android.graphics.Color.WHITE)
            heaveToButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_heave_to)
            )
            heaveToButton.setTextColor(android.graphics.Color.WHITE)
            motorReturnButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_motor_return)
            )
            motorReturnButton.setTextColor(android.graphics.Color.WHITE)
            holdHeadingButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_hold_heading)
            )
            holdHeadingButton.setTextColor(android.graphics.Color.WHITE)
            sarPatternsButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_sar)
            )
            sarPatternsButton.setTextColor(android.graphics.Color.WHITE)
            maneuversButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.nautical_mob_btn_maneuvers)
            )
            maneuversButton.setTextColor(android.graphics.Color.WHITE)
        }
    }
}
