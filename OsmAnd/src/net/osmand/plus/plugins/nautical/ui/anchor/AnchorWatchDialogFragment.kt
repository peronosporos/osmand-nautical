package net.osmand.plus.plugins.nautical.ui.anchor

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputEditText
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.AnchorCalculator
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.base.BaseMaterialBottomSheetDialogFragment
import net.osmand.plus.plugins.nautical.viewmodel.AnchorCalculatorViewModel
import java.util.Locale
import net.osmand.plus.plugins.nautical.ui.showWithNightTreatment

/**
 * Fragment for configuring the enhanced anchor watch.
 */
class AnchorWatchDialogFragment : BaseMaterialBottomSheetDialogFragment() {

    private lateinit var viewModel: AnchorCalculatorViewModel

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.dialog_anchor_watch, container, false)
    }

    private var btnQuickDropBow: MaterialButton? = null
    private var btnDropAnchor: MaterialButton? = null
    private var btnDisarmAnchor: MaterialButton? = null
    private var btnPreviewMap: MaterialButton? = null
    private var txtSensorWarning: TextView? = null
    private var txtSubmarineHazardWarning: TextView? = null
    private var txtResultRode: TextView? = null

    private var layoutSkInfo: View? = null
    private var txtRodeDeployed: TextView? = null
    private var layoutWindlass: View? = null
    private var btnWindlassUp: MaterialButton? = null
    private var btnWindlassDown: MaterialButton? = null
    private var isDepthManuallyEdited: Boolean = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val app = requireActivity().application as OsmandApplication
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AnchorCalculatorViewModel(app) as T
            }
        }
        viewModel = ViewModelProvider(this, factory)[AnchorCalculatorViewModel::class.java]

        // Restore the manual-depth flag before the live state observer is
        // wired, so a rotation cannot reset it mid-edit.
        isDepthManuallyEdited = savedInstanceState?.getBoolean(KEY_DEPTH_MANUALLY_EDITED, false) ?: false

        val editDepth = view.findViewById<TextInputEditText>(R.id.edit_depth)
        val editBowRollerHeight = view.findViewById<TextInputEditText>(R.id.edit_bow_roller_height)
        val editTide = view.findViewById<TextInputEditText>(R.id.edit_tide)
        val editBowOffset = view.findViewById<TextInputEditText>(R.id.edit_bow_offset)
        val editFreeboard = view.findViewById<TextInputEditText>(R.id.edit_freeboard)
        val editSafetyMargin = view.findViewById<TextInputEditText>(R.id.edit_safety_margin)
        val editLat = view.findViewById<TextInputEditText>(R.id.edit_anchor_lat)
        val editLon = view.findViewById<TextInputEditText>(R.id.edit_anchor_lon)
        val toggleRatio = view.findViewById<MaterialButtonToggleGroup>(R.id.toggle_ratio)
        val btnApplyCalculatedRadius = view.findViewById<MaterialButton>(R.id.btn_apply_calculated_radius)
        txtResultRode = view.findViewById(R.id.txt_result_rode)
        btnQuickDropBow = view.findViewById(R.id.btn_quick_drop_bow)
        btnDropAnchor = view.findViewById(R.id.btn_drop_anchor)
        btnDisarmAnchor = view.findViewById(R.id.btn_disarm_anchor)
        btnPreviewMap = view.findViewById(R.id.btn_preview_map)
        txtSensorWarning = view.findViewById(R.id.txt_sensor_warning)
        txtSubmarineHazardWarning = view.findViewById(R.id.txt_submarine_hazard_warning)

        layoutSkInfo = view.findViewById(R.id.layout_sk_anchor_info)
        txtRodeDeployed = view.findViewById(R.id.txt_rode_deployed)
        layoutWindlass = view.findViewById(R.id.layout_windlass_quick_control)
        btnWindlassUp = view.findViewById(R.id.btn_dlg_windlass_up)
        btnWindlassDown = view.findViewById(R.id.btn_dlg_windlass_down)

        val btnDepthMinus5 = view.findViewById<MaterialButton>(R.id.btn_depth_minus_5)
        val btnDepthPlus5 = view.findViewById<MaterialButton>(R.id.btn_depth_plus_5)
        val btnMarginMinus10 = view.findViewById<MaterialButton>(R.id.btn_margin_minus_10)
        val btnMarginPlus10 = view.findViewById<MaterialButton>(R.id.btn_margin_plus_10)

        // Bind initial values
        editDepth.setText(viewModel.depth.value.toString())
        editBowRollerHeight?.setText(viewModel.bowRollerHeight.value.toString())
        editTide.setText(viewModel.tideRise.value.toString())
        editBowOffset.setText(viewModel.bowOffset.value.toString())
        editFreeboard.setText(viewModel.freeboard.value.toString())
        editSafetyMargin.setText(viewModel.safetyMargin.value.toString())
        
        if (viewModel.anchorLat.value != 0.0) editLat.setText(viewModel.anchorLat.value.toString())
        if (viewModel.anchorLon.value != 0.0) editLon.setText(viewModel.anchorLon.value.toString())
        
        when (viewModel.scopeRatio.value) {
            5f -> toggleRatio.check(R.id.btn_ratio_all_chain)
            7f -> toggleRatio.check(R.id.btn_ratio_rope_chain)
            8f -> toggleRatio.check(R.id.btn_ratio_storm)
            else -> toggleRatio.check(R.id.btn_ratio_all_chain)
        }

        // Stepper Button Listeners
        btnDepthMinus5?.setOnClickListener {
            val cur = editDepth.text?.toString()?.toFloatOrNull() ?: viewModel.depth.value
            val next = (cur - 5f).coerceAtLeast(1f)
            isDepthManuallyEdited = true
            editDepth.setText(String.format(Locale.US, "%.1f", next))
        }

        btnDepthPlus5?.setOnClickListener {
            val cur = editDepth.text?.toString()?.toFloatOrNull() ?: viewModel.depth.value
            val next = cur + 5f
            isDepthManuallyEdited = true
            editDepth.setText(String.format(Locale.US, "%.1f", next))
        }

        // EB11-09: these steppers adjust the SAFETY-MARGIN field (the rode is a
        // derived output and cannot be stepped); the IDs were renamed to stop
        // lying about the effect. The buttons keep their placement and labels.
        btnMarginMinus10?.setOnClickListener {
            val curMargin = editSafetyMargin.text?.toString()?.toFloatOrNull() ?: viewModel.safetyMargin.value
            val next = (curMargin - 10f).coerceAtLeast(0f)
            editSafetyMargin.setText(String.format(Locale.US, "%.1f", next))
        }

        btnMarginPlus10?.setOnClickListener {
            val curMargin = editSafetyMargin.text?.toString()?.toFloatOrNull() ?: viewModel.safetyMargin.value
            val next = curMargin + 10f
            editSafetyMargin.setText(String.format(Locale.US, "%.1f", next))
        }

        // Input Listeners
        editDepth.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                if (editDepth.hasFocus()) {
                    isDepthManuallyEdited = true
                }
                s?.toString()?.toFloatOrNull()?.let { viewModel.setDepth(it) }
            }
        })

        editBowRollerHeight?.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toFloatOrNull()?.let { viewModel.setBowRollerHeight(it) }
            }
        })

        editTide.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toFloatOrNull()?.let { viewModel.setTideRise(it) }
            }
        })

        editBowOffset.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toFloatOrNull()?.let { viewModel.setBowOffset(it) }
            }
        })

        editFreeboard.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toFloatOrNull()?.let { viewModel.setFreeboard(it) }
            }
        })

        editSafetyMargin.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toFloatOrNull()?.let { viewModel.setSafetyMargin(it) }
            }
        })

        editLat.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toDoubleOrNull()?.let { 
                    viewModel.setAnchorLat(it)
                    app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.set(it)
                    app.osmandMap?.refreshMap()
                }
            }
        })

        editLon.addTextChangedListener(object : SimpleTextWatcher() {
            override fun afterTextChanged(s: Editable?) {
                s?.toString()?.toDoubleOrNull()?.let { 
                    viewModel.setAnchorLon(it)
                    app.settings.NAUTICAL_ANCHOR_PREVIEW_LON.set(it)
                    app.osmandMap?.refreshMap()
                }
            }
        })

        toggleRatio.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val ratio = when (checkedId) {
                    R.id.btn_ratio_all_chain -> 5f
                    R.id.btn_ratio_rope_chain -> 7f
                    R.id.btn_ratio_storm -> 8f
                    else -> 5f
                }
                viewModel.setScopeRatio(ratio)
            }
        }

        btnApplyCalculatedRadius?.setOnClickListener {
            viewModel.applyCalculatedRadius()
            app.showToastMessage(R.string.nautical_anchor_set)
            dismiss()
        }

        btnQuickDropBow?.setOnClickListener {
            viewModel.dropAnchorAtBow()
            app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.set(0.0)
            app.settings.NAUTICAL_ANCHOR_PREVIEW_LON.set(0.0)
            app.showToastMessage(R.string.nautical_anchor_btn_drop)
            dismiss()
        }

        btnDropAnchor?.setOnClickListener {
            viewModel.dropAnchor()
            app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.set(0.0)
            app.settings.NAUTICAL_ANCHOR_PREVIEW_LON.set(0.0)
            app.showToastMessage(R.string.nautical_anchor_btn_drop)
            dismiss()
        }

        btnPreviewMap?.setOnClickListener {
            val currentLat = viewModel.anchorLat.value
            val currentLon = viewModel.anchorLon.value
            
            app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.set(currentLat)
            app.settings.NAUTICAL_ANCHOR_PREVIEW_LON.set(currentLon)
            // EB11-10: same watch-circle formula as the live collector above.
            app.settings.NAUTICAL_ANCHOR_PREVIEW_RADIUS.set(AnchorCalculator.calculateTotalRadius(
                viewModel.recommendedRode.value,
                viewModel.bowOffset.value.toDouble(),
                viewModel.safetyMargin.value.toDouble(),
            ).toFloat())
            
            app.osmandMap?.refreshMap()
            app.showToastMessage(R.string.nautical_anchor_moved_to_tap)
            
            // TASK-049: Implement manual drag via interaction with map layers
            dismiss()
        }

        // Snail-Trail Playback Slider
        val sliderPlayback = view.findViewById<com.google.android.material.slider.Slider>(R.id.slider_anchor_playback)
        val txtPlaybackTime = view.findViewById<TextView>(R.id.txt_playback_time)
        val anchorMapLayer = app.osmandMap?.mapView?.getLayerByClass(AnchorWatchMapLayer::class.java)

        sliderPlayback?.addOnChangeListener { _, value, _ ->
            val minAgo = (60 - value.toInt())
            anchorMapLayer?.playbackMinuteOffset = value.toInt()
            txtPlaybackTime?.text = if (minAgo == 0) getString(R.string.nautical_anchor_track_history_live) else getString(R.string.nautical_anchor_track_history_fmt, minAgo)
            app.osmandMap?.mapView?.refreshMap()
        }

        val isNight = NauticalPlugin.isNightVision(app)
        if (isNight) {
            sliderPlayback?.trackActiveTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_primary))
            sliderPlayback?.thumbTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_primary))
            txtPlaybackTime?.setTextColor(ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_primary))
        }

        btnDisarmAnchor?.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.nautical_disarm_anchor_watch)
                .setMessage(R.string.nautical_confirm_disarm_anchor)
                .setPositiveButton(R.string.shared_string_yes) { _, _ ->
                    viewModel.clearAnchor()
                    app.settings.NAUTICAL_ANCHOR_PREVIEW_LAT.set(0.0)
                    app.settings.NAUTICAL_ANCHOR_PREVIEW_LON.set(0.0)
                    dismiss()
                }
                .setNegativeButton(R.string.shared_string_no, null)
                .showWithNightTreatment()
        }

        // Real-time calculation and sensor validation
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                launch {
                    viewModel.anchorLat.collectLatest { lat ->
                        if (editLat.text?.toString()?.toDoubleOrNull() != lat) {
                            editLat.setText(lat.toString())
                        }
                    }
                }
                launch {
                    viewModel.anchorLon.collectLatest { lon ->
                        if (editLon.text?.toString()?.toDoubleOrNull() != lon) {
                            editLon.setText(lon.toString())
                        }
                    }
                }
                launch {
                    viewModel.recommendedRode.collectLatest { rode ->
                        txtResultRode?.text = String.format(Locale.US, "%s %.1f m", getString(R.string.nautical_anchor_result_rode), rode)
                        // EB11-10: preview the circle the watch will actually enforce
                        // (rode + bowOffset + margin), not the bare rode length.
                        app.settings.NAUTICAL_ANCHOR_PREVIEW_RADIUS.set(AnchorCalculator.calculateTotalRadius(
                            rode,
                            viewModel.bowOffset.value.toDouble(),
                            viewModel.safetyMargin.value.toDouble(),
                        ).toFloat())
                    }
                }
                launch {
                    NauticalPlugin.engine?.marineStateFlow?.collectLatest { state ->
                        val caps = NauticalPlugin.getInstance()?.capabilityManager?.capabilities?.value
                        
                        layoutSkInfo?.visibility = if (caps?.hasChainCounter == true || caps?.hasWindlassControl == true) View.VISIBLE else View.GONE
                        
                        if (caps?.hasChainCounter == true && state.rodeDeployed != null) {
                            txtRodeDeployed?.text = String.format(Locale.US, getString(R.string.nautical_rode_deployed_fmt), state.rodeDeployed)
                        } else {
                            txtRodeDeployed?.text = getString(R.string.nautical_chain_counter_offline)
                        }

                        layoutWindlass?.visibility = if (caps?.hasWindlassControl == true) View.VISIBLE else View.GONE
                        val engineOk = state.isEngineRunning
                        btnWindlassUp?.isEnabled = engineOk
                        btnWindlassDown?.isEnabled = engineOk

                        // Item 13 Fix: Reflect real-time switch state
                        val upActive = state.switches["electrical.switches.windlass.up"] == true
                        val downActive = state.switches["electrical.switches.windlass.down"] == true
                        
                        btnWindlassUp?.isPressed = upActive
                        btnWindlassDown?.isPressed = downActive

                        setupWindlassButton(btnWindlassUp, "electrical.switches.windlass.up")
                        setupWindlassButton(btnWindlassDown, "electrical.switches.windlass.down")

                        val hasGps = state.latitude != null && state.longitude != null && !state.stalePaths.contains("navigation.position")
                        
                        // Relaxed requirement: Allow manual depth fallback
                        val isSafe = hasGps
                        btnQuickDropBow?.isEnabled = isSafe
                        btnDropAnchor?.isEnabled = isSafe
                        
                        val subHazard = NauticalPlugin.getInstance()?.safetyEvaluator?.violatedSubmarineHazardFeatureId != null
                        txtSubmarineHazardWarning?.visibility = if (subHazard) View.VISIBLE else View.GONE

                        val liveDepth = state.depthBelowTransducer ?: state.depthSurfaceToTransducer ?: state.depthBelowKeel
                        val hasDepth = liveDepth != null && !state.stalePaths.contains("environment.depth.belowTransducer")
                        txtSensorWarning?.visibility = if (hasDepth) View.GONE else View.VISIBLE
                        if (!hasDepth) {
                            txtSensorWarning?.text = getString(R.string.nautical_depth_unavailable)
                        } else if (!isDepthManuallyEdited && (viewModel.depth.value == 0f || editDepth.text.isNullOrEmpty() || editDepth.text.toString() == "0.0")) {
                            viewModel.setDepth(liveDepth.toFloat())
                            editDepth.setText(String.format(Locale.US, "%.1f", liveDepth))
                        }
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        val app = requireActivity().application as OsmandApplication
        app.osmandMap?.mapView?.getLayerByClass(AnchorWatchMapLayer::class.java)?.playbackMinuteOffset = null
        app.osmandMap?.mapView?.refreshMap()
        super.onDestroyView()
        btnQuickDropBow = null
        btnDropAnchor = null
        btnDisarmAnchor = null
        btnPreviewMap = null
        txtSensorWarning = null
        txtResultRode = null
        layoutSkInfo = null
        txtRodeDeployed = null
        layoutWindlass = null
        btnWindlassUp = null
        btnWindlassDown = null
    }

    private fun setupWindlassButton(button: MaterialButton?, path: String) {
        button?.setOnTouchListener { v, event ->
            if (!button.isEnabled) return@setOnTouchListener false
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    NauticalPlugin.engine?.setSwitch(path, true)
                    v.isPressed = true
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    NauticalPlugin.engine?.setSwitch(path, false)
                    // Item 12 Fix: Redundant fail-safe off commands
                    viewLifecycleOwner.lifecycleScope.launch {
                        delay(500)
                        NauticalPlugin.engine?.setSwitch(path, false)
                        delay(1000)
                        NauticalPlugin.engine?.setSwitch(path, false)
                    }
                    v.isPressed = false
                    v.performClick()
                    true
                }
                else -> false
            }
        }
    }

    abstract class SimpleTextWatcher : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Losing this flag on rotation would let the next live depth
        // emission overwrite a manually entered depth.
        outState.putBoolean(KEY_DEPTH_MANUALLY_EDITED, isDepthManuallyEdited)
    }

    companion object {
        const val TAG = "AnchorWatchDialogFragment"
        private const val KEY_DEPTH_MANUALLY_EDITED = "anchor_depth_manually_edited"

        /**
         * Shows the anchor watch configuration dialog safely.
         */
        fun show(fragmentManager: androidx.fragment.app.FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                AnchorWatchDialogFragment().show(fragmentManager, TAG)
            }
        }
    }
}
