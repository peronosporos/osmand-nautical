package net.osmand.plus.plugins.nautical.ui.anchor

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter
import net.osmand.plus.plugins.nautical.maneuvers.WeighingAnchorManeuver
import net.osmand.plus.plugins.nautical.viewmodel.AnchorCalculatorViewModel
import net.osmand.plus.plugins.nautical.ui.INauticalHudHeader
import net.osmand.plus.utils.AndroidUtils

class AnchorWatchHudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr), INauticalHudHeader {

    private val txtRadius: TextView
    private val txtRode: TextView
    private val btnWeigh: MaterialButton
    private val btnAdjustScope: MaterialButton
    private val btnResetAnchorPos: MaterialButton
    private val imgIcon: ImageView
    private val dividerView: View
    private val container: View

    private val nightBackgroundDrawable: GradientDrawable by lazy {
        GradientDrawable().apply {
            setColor(0xEE120000.toInt())
            setStroke((1.5f * resources.displayMetrics.density).toInt(), 0xFFFF1744.toInt())
            cornerRadius = 8f * resources.displayMetrics.density
        }
    }

    init {
        LayoutInflater.from(context).inflate(R.layout.nautical_anchor_watch_hud, this, true)
        container = findViewById(R.id.anchor_hud_container)
        txtRadius = findViewById(R.id.txt_anchor_radius)
        txtRode = findViewById(R.id.txt_rode_deployed)
        btnWeigh = findViewById(R.id.btn_weigh_anchor)
        btnAdjustScope = findViewById(R.id.btn_adjust_scope)
        btnResetAnchorPos = findViewById(R.id.btn_reset_anchor_pos)
        imgIcon = findViewById(R.id.img_anchor_icon)
        dividerView = findViewById(R.id.divider_anchor_hud)
        
        setBackgroundResource(R.drawable.bg_nautical_hud_panel)
        
        btnWeigh.setOnClickListener {
            val plugin = NauticalPlugin.getInstance() ?: return@setOnClickListener
            val lat = plugin.application.settings.NAUTICAL_ANCHOR_LAT.get()
            val lon = plugin.application.settings.NAUTICAL_ANCHOR_LON.get()
            // Both coordinates must be known: a (lat, 0.0) pair would arm the
            // weighing-anchor maneuver against a fabricated drop point on the
            // prime meridian.
            if (lat != 0.0 && lon != 0.0) {
                (plugin.maneuverManager?.getManeuverById("weighing_anchor") as? WeighingAnchorManeuver)?.let {
                    it.setDropPoint(lat, lon)
                    plugin.maneuverManager?.setActiveManeuver("weighing_anchor")
                }
            }
        }

        btnAdjustScope.setOnClickListener {
            val act = context as? androidx.fragment.app.FragmentActivity ?: return@setOnClickListener
            AnchorWatchDialogFragment().show(act.supportFragmentManager, "AnchorWatchDialog")
        }

        bindResetAnchorAction()
    }

    private fun bindResetAnchorAction() {
        btnResetAnchorPos.setOnClickListener {
            val plugin = NauticalPlugin.getInstance() ?: return@setOnClickListener
            val state = NauticalPlugin.engine?.getCurrentState()
            val lat = state?.latitude ?: plugin.application.settings.NAUTICAL_ANCHOR_LAT.get()
            val lon = state?.longitude ?: plugin.application.settings.NAUTICAL_ANCHOR_LON.get()
            if (lat != 0.0 && lon != 0.0) {
                plugin.anchorWatchdog?.setAnchor(lat, lon)
                plugin.application.showToastMessage(R.string.nautical_anchor_set)
            }
        }
    }

    fun update() {
        val plugin = NauticalPlugin.getInstance() ?: return
        val app = plugin.application
        val state = NauticalPlugin.engine?.getCurrentState() ?: return
        val caps = plugin.capabilityManager?.capabilities?.value ?: return
        
        val isNight = NauticalPlugin.isNightVision(app)
        applyNightVisionTheme(isNight)

        val anchorLat = app.settings.NAUTICAL_ANCHOR_LAT.get()
        val radius = if (anchorLat != 0.0) app.settings.NAUTICAL_ANCHOR_RADIUS.get() else null

        if (radius != null || (caps.hasChainCounter && state.rodeDeployed != null)) {
            isVisible = true
            
            val shallowQuad = plugin.anchorWatchdog?.shallowHazardQuadrant?.value
            val isChafeActive = plugin.anchorWatchdog?.isChafeAdvisoryActive?.value == true
            val isOverload = plugin.anchorWatchdog?.isWindlassOverload?.value == true
            val surgeCycles = plugin.anchorWatchdog?.waveSurgeCycles?.value ?: 0
            val isWindShiftRisk = plugin.anchorWatchdog?.isWindShiftBreakoutRisk?.value == true
            val windShiftDelta = plugin.anchorWatchdog?.windShiftDeltaDeg?.value ?: 0.0

            val radiusStr = if (isOverload) {
                txtRadius.setTextColor(0xFFFF1744.toInt())
                context.getString(R.string.nautical_anchor_snag_overload)
            } else if (isWindShiftRisk) {
                txtRadius.setTextColor(0xFFFF1744.toInt())
                context.getString(R.string.nautical_anchor_breakout_risk_fmt, windShiftDelta.toInt())
            } else if (isChafeActive) {
                txtRadius.setTextColor(0xFFFF1744.toInt())
                context.getString(R.string.nautical_anchor_chafe_fmt, surgeCycles)
            } else if (shallowQuad != null) {
                txtRadius.setTextColor(0xFFFF1744.toInt())
                context.getString(R.string.nautical_anchor_shallow_quadrant_fmt, shallowQuad)
            } else {
                radius?.let {
                    val (v, u) = SignalKUnitConverter.formatValue(app, app.settings, it.toDouble(), "Radius")
                    context.getString(R.string.nautical_anchor_radius_fmt, v, u)
                } ?: context.getString(R.string.nautical_anchor_not_set)
            }
            txtRadius.text = radiusStr

            if (isOverload) {
                btnResetAnchorPos.text = context.getString(R.string.nautical_anchor_pay_out_2m)
                // EB10-02: hold-to-run windlass contract (the dialog's own windlass
                // idiom): the windlass runs only while the button is held. The meters
                // value is ADVISORY (no payout-rate feedback exists, so a meter-count
                // auto-stop would fabricate a rate); the finger is the stop mechanism.
                btnResetAnchorPos.setOnTouchListener { v, event ->
                    when (event.action) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            NauticalPlugin.electrical?.startWindlassPayout(2.0)
                            v.isPressed = true
                            true
                        }
                        android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                            NauticalPlugin.electrical?.stopWindlassPayout()
                            // Redundant fail-safe off commands (the dialog's Item-12 pattern)
                            v.postDelayed({ NauticalPlugin.electrical?.stopWindlassPayout() }, 500)
                            v.postDelayed({ NauticalPlugin.electrical?.stopWindlassPayout() }, 1500)
                            v.isPressed = false
                            plugin.anchorWatchdog?.clearWindlassOverload()
                            update()
                            v.performClick()
                            true
                        }
                        else -> false
                    }
                }
            } else if (isChafeActive) {
                // EB10-02: clear the hold-to-run touch listener when the state
                // changes, or the chafe/base click actions would never fire.
                btnResetAnchorPos.setOnTouchListener(null)
                btnResetAnchorPos.text = context.getString(R.string.nautical_anchor_reset_chafe)
                btnResetAnchorPos.setOnClickListener {
                    plugin.anchorWatchdog?.resetChafeCycleCounter()
                    update()
                }
            } else {
                // Restore the base action: without this, a cleared overload or
                // chafe advisory left the "pay out rode" handler()/text bound
                // forever, and the reset-position function was unreachable.
                btnResetAnchorPos.setOnTouchListener(null)
                btnResetAnchorPos.setText(R.string.shared_string_reset)
                bindResetAnchorAction()
            }
            
            val isHighLoad = plugin.anchorWatchdog?.isHighRodeLoad?.value == true
            val tension = plugin.anchorWatchdog?.rodeTensionKg?.value ?: 0.0

            val depth = (state.depthBelowTransducer ?: state.depthBelowKeel ?: app.settings.NAUTICAL_ANCHOR_DEPTH.get().toDouble()).coerceAtLeast(1.0)
            val tideRise = app.settings.NAUTICAL_ANCHOR_TIDE_RISE.get().toDouble()
            val freeboard = app.settings.NAUTICAL_ANCHOR_FREEBOARD.get().toDouble()
            val targetScope = app.settings.NAUTICAL_ANCHOR_SCOPE_RATIO.get().toDouble()
            val bowRoller = AnchorCalculatorViewModel.persistedBowRollerHeightMeters(app.settings).toDouble()
            val minRodeRequired = (depth + tideRise + freeboard + bowRoller) * targetScope
            val deployed = state.rodeDeployed

            val rodeStr = if (deployed != null) {
                val ft = (deployed * 3.28084).toInt()
                val isScopeOk = deployed >= minRodeRequired
                val scopeBadge = if (isScopeOk) context.getString(R.string.nautical_anchor_scope_ok) else context.getString(R.string.nautical_anchor_scope_insufficient)
                if (isHighLoad) {
                    context.getString(R.string.nautical_anchor_rode_high_fmt, deployed.toInt(), ft, scopeBadge, tension.toInt())
                } else {
                    context.getString(R.string.nautical_anchor_rode_fmt, deployed.toInt(), ft, scopeBadge)
                }
            } else if (isHighLoad) {
                context.getString(R.string.nautical_anchor_rode_high_only_fmt, tension.toInt())
            } else {
                context.getString(R.string.nautical_anchor_rode_none)
            }
            txtRode.text = rodeStr
            if (isHighLoad || (deployed != null && deployed < minRodeRequired)) {
                txtRode.setTextColor(0xFFFF1744.toInt())
            } else if (deployed != null && deployed >= minRodeRequired) {
                txtRode.setTextColor(
                if (isNight) 0xFFFF8A80.toInt()
                else androidx.core.content.ContextCompat.getColor(context, R.color.nautical_status_green)
            )
            } else if (!isNight) {
                txtRode.setTextColor(AndroidUtils.getColorFromAttr(context, R.attr.text_color_primary_v2))
            }

            // Only show weigh anchor button if anchor is set and not already weighing
            val mm = plugin.maneuverManager
            btnWeigh.isVisible = anchorLat != 0.0 && mm?.activeManeuver !is WeighingAnchorManeuver
        } else {
            isVisible = false
        }
    }

    private fun applyNightVisionTheme(isNight: Boolean) {
        if (isNight) {
            background = nightBackgroundDrawable
            imgIcon.setColorFilter(0xFFFF1744.toInt())
            txtRadius.setTextColor(0xFFFF1744.toInt())
            txtRode.setTextColor(0xFFFF1744.toInt())
            dividerView.setBackgroundColor(0x40FF1744.toInt())
            btnWeigh.setTextColor(0xFFFF8A80.toInt())
            btnAdjustScope.setTextColor(0xFFFF8A80.toInt())
            btnResetAnchorPos.setTextColor(0xFFFF8A80.toInt())
        } else {
            setBackgroundResource(R.drawable.bg_nautical_hud_panel)
            val primaryColor = AndroidUtils.getColorFromAttr(context, R.attr.text_color_primary_v2)
            imgIcon.setColorFilter(primaryColor)
            txtRadius.setTextColor(primaryColor)
            txtRode.setTextColor(primaryColor)
            dividerView.setBackgroundColor(AndroidUtils.getColorFromAttr(context, R.attr.divider_color))
            val btnColor = AndroidUtils.getColorFromAttr(context, R.attr.active_color_primary_v2)
            btnWeigh.setTextColor(btnColor)
            btnAdjustScope.setTextColor(btnColor)
            btnResetAnchorPos.setTextColor(btnColor)
        }
    }

    override fun applyNightVision(enabled: Boolean) {
        applyNightVisionTheme(enabled)
    }

    override fun setCompactMode(enabled: Boolean) {
        val p = if (enabled) 2 else 8
        val px = (p * resources.displayMetrics.density).toInt()
        setPadding(px, px, px, px)
    }
}
