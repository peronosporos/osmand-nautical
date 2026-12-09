package net.osmand.plus.plugins.nautical.ui.cockpit

import android.graphics.Color
import net.osmand.plus.plugins.nautical.ui.NauticalNightWindowHelper
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.NauticalModeAutoSwitchManager
import net.osmand.plus.plugins.nautical.engine.SignalKEngine
import net.osmand.plus.plugins.nautical.ui.hud.NauticalCockpitHudView

/**
 * The Cockpit shell: a single full-screen surface that mounts one cockpit pane at a
 * time (Helmsman instruments today; Helm/Nav/VHF/Watchkeeper panes migrate here from
 * the HUD view system step by step — see docs/nautical/ARCHITECTURE.md).
 *
 * The shell owns: screen-on behaviour, the pane selector, pane lifecycle bracketing
 * [CockpitScreen.onStart]/[CockpitScreen.onStop], emergency visibility (an active MOB
 * always takes over the top strip with maximum contrast), and exit handling.
 */
class CockpitShellActivity : AppCompatActivity() {

    private val app: OsmandApplication get() = application as OsmandApplication

    private lateinit var registry: CockpitScreenRegistry
    private lateinit var paneHost: FrameLayout
    private lateinit var mobBanner: TextView

    private var currentPane: CockpitScreen? = null
    private var modeStrip: NauticalCockpitHudView? = null
    private var modeSwitchManager: NauticalModeAutoSwitchManager? = null
    private var mobBannerShown = false
    private var rootLayout: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // The cockpit runs in its own window outside the map activity, so the
        // night vision filter applied to the map decor view does not reach it.
        // Apply the shared window treatment so the whole cockpit turns red and
        // dims in night vision mode, like the map and all nautical sheets.
        NauticalNightWindowHelper.applyToWindow(window, app)

        registry = CockpitScreenRegistry.createDefault(app)

        val night = CockpitScreenTheme.isDark(app)
        val bg = if (night) ContextCompat.getColor(this, R.color.nautical_cockpit_night_bg) else ContextCompat.getColor(this, R.color.nautical_cockpit_day_bg)
        val fg = if (night) ContextCompat.getColor(this, R.color.nautical_cockpit_night_fg) else ContextCompat.getColor(this, R.color.nautical_cockpit_day_fg)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            // Full-screen cockpit: keep pages clear of system bars
            // (gesture nav, notches) without extra inset plumbing.
            fitsSystemWindows = true
        }
        rootLayout = root

        // MOB emergency strip: hidden by default, shown with maximum contrast on isMobActive.
        mobBanner = TextView(this).apply {
            setText(R.string.nautical_cockpit_mob_banner)
            setTextColor(Color.BLACK)
            setBackgroundColor(ContextCompat.getColor(this@CockpitShellActivity, R.color.nautical_cockpit_stage_danger))
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            val h = (14 * resources.displayMetrics.density).toInt()
            setPadding(h / 2, h / 2, h / 2, h / 2)
            visibility = android.view.View.GONE
        }
        root.addView(
            mobBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // Context mode strip: auto-switching PASSAGE/MOTORING/ANCHOR profile.
        // EB17-02: created on demand in bindEngine (driven by
        // NauticalPlugin.engineFlow in the collector below) and inserted at
        // index 1, between this MOB banner and the pane host, so it also
        // appears when the engine connects after the cockpit opens.

        paneHost = FrameLayout(this)
        root.addView(
            paneHost,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        // Pane selector: one button per registered concern, declaration order.
        val selector = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val available = registry.available()
        available.forEach { id ->
            val button = Button(this).apply {
                text = paneName(id)
                setTextColor(fg)
                setBackgroundColor(if (night) ContextCompat.getColor(this@CockpitShellActivity, R.color.nautical_cockpit_night_button_bg) else ContextCompat.getColor(this@CockpitShellActivity, R.color.nautical_cockpit_day_button_bg))
                isAllCaps = false
                setOnClickListener { mount(id) }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            val m = (6 * resources.displayMetrics.density).toInt()
            lp.setMargins(m, m, m, m)
            selector.addView(button, lp)
        }
        root.addView(
            selector,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        setContentView(root)

        // Emergency observation: MOB must take over the cockpit regardless of active pane.
        // EB17-02: bind through engineFlow instead of capturing the nullable
        // engine once, so a cockpit opened before the first connection starts
        // watching when the engine appears (and re-binds when the engine is
        // re-created on reconnect) instead of staying blind for the whole
        // activity lifetime.
        lifecycleScope.launch {
            NauticalPlugin.engineFlow.collectLatest { engine ->
                if (engine == null) return@collectLatest
                bindEngine(engine)
                engine.marineStateFlow.collect { state ->
                    if (state.isMobActive) showMobBanner() else hideMobBanner()
                    modeStrip?.updateTelemetry(state, app)
                }
            }
        }

        if (available.isNotEmpty()) {
            mount(available.first())
        }
    }

    /**
     * EB17-02: creates (once) and binds the context mode strip to this
     * engine's data broker. Called from the engineFlow collector, so it runs
     * for the engine present at onCreate and again for an engine that appears
     * later; on engine re-creation the old switch manager is stopped and a
     * new one is bound to the fresh broker (the strip view itself is
     * engine-agnostic and is reused).
     */
    private fun bindEngine(engine: SignalKEngine) {
        if (app.settings.NAUTICAL_COCKPIT_MODE_STRIP_ENABLED.get() && engine.dataBroker != null) {
            if (modeStrip == null) {
                val strip = NauticalCockpitHudView(this)
                // Red night-vision palette only for true night-vision mode.
                // A dark app theme is handled inside the strip by the shared
                // semantic palette (NauticalColorResolver), not by the red filter.
                strip.applyNightVision(NauticalPlugin.isNightVision(app))
                rootLayout?.addView(
                    strip,
                    1, // between the MOB banner and the pane host
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                modeStrip = strip
            }
            modeSwitchManager?.stop()
            modeSwitchManager = NauticalModeAutoSwitchManager(app, engine.dataBroker!!).also {
                it.attachHudView(modeStrip!!)
            }
        }
    }

    override fun onDestroy() {
        currentPane?.onStop()
        currentPane = null
        modeSwitchManager?.stop()
        modeSwitchManager = null
        modeStrip = null
        super.onDestroy()
    }

    private fun mount(id: CockpitScreenId) {
        val pane = registry.pane(id) ?: return
        currentPane?.onStop()
        currentPane = null
        paneHost.removeAllViews()
        val view = pane.onCreateView(this, paneHost)
        paneHost.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        currentPane = pane
        pane.onStart()
    }

    private fun paneName(id: CockpitScreenId): String = when (id) {
        CockpitScreenId.INSTRUMENTS -> app.getString(R.string.nautical_cockpit_pane_instruments)
        CockpitScreenId.HELM -> app.getString(R.string.nautical_cockpit_pane_helm)
        CockpitScreenId.NAV -> app.getString(R.string.nautical_cockpit_pane_nav)
        CockpitScreenId.VHF -> app.getString(R.string.nautical_cockpit_pane_vhf)
        CockpitScreenId.WATCHKEEPER -> app.getString(R.string.nautical_cockpit_pane_watchkeeper)
        CockpitScreenId.EMERGENCY -> app.getString(R.string.nautical_cockpit_pane_emergency)
    }

    private fun showMobBanner() {
        if (!mobBannerShown) {
            mobBannerShown = true
            mobBanner.visibility = android.view.View.VISIBLE
        }
    }

    private fun hideMobBanner() {
        if (mobBannerShown) {
            mobBannerShown = false
            mobBanner.visibility = android.view.View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-sync in case night vision was toggled on the map while the
        // cockpit was paused.
        NauticalNightWindowHelper.applyToWindow(window, app)
    }
}
