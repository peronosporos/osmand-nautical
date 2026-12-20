package net.osmand.plus.plugins.nautical.grib.ui

import android.os.Bundle
import net.osmand.plus.plugins.nautical.ui.NauticalNightWindowHelper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.grib.repository.GribStatus
import net.osmand.plus.plugins.nautical.grib.parser.GribImportReport
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import net.osmand.plus.plugins.nautical.ui.showWithNightTreatment

class GribManagerBottomSheet : BottomSheetDialogFragment() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var progressBar: ProgressBar
    private lateinit var errorMsg: TextView
    private lateinit var isobarStepSpinner: android.widget.Spinner
    private lateinit var waveToSwitch: com.google.android.material.switchmaterial.SwitchMaterial

    /** Summary line of the code-built fallback-wind row (res wave 3), refreshed after the dialog writes. */
    private var fallbackWindSummary: TextView? = null
    private val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    // Forecast Playback Controls
    private var txtPlaybackTime: TextView? = null
    private var btnPlayPause: com.google.android.material.button.MaterialButton? = null
    private var btnStepPrev: com.google.android.material.button.MaterialButton? = null
    private var btnStepNext: com.google.android.material.button.MaterialButton? = null
    private var playbackSeekBar: android.widget.SeekBar? = null
    private var speedSpinner: android.widget.Spinner? = null

    private var playbackJob: kotlinx.coroutines.Job? = null
    private var isPlaying = false
    private var playbackDelayMs = 1500L
    private var timeSteps: List<net.osmand.plus.plugins.nautical.grib.parser.TimeStepGrid> = emptyList()
    private var currentStepIndex = 0
    private var baseTimestamp = 0L

    private val timeFormat = SimpleDateFormat("EEE HH:mm 'UTC'", Locale.getDefault()).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val importLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { handleImportedUri(it) }
    }

    companion object {
        const val TAG = "GribManagerBottomSheet"

        fun show(fragmentManager: androidx.fragment.app.FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                GribManagerBottomSheet().show(fragmentManager, TAG)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val app = (activity?.application as? net.osmand.plus.OsmandApplication)
        val night = app?.daynightHelper?.isNightMode(net.osmand.plus.settings.enums.ThemeUsageContext.APP) ?: false
        val themedCtx = net.osmand.plus.utils.UiUtilities.getThemedContext(requireContext(), night)
        return LayoutInflater.from(themedCtx).inflate(R.layout.bottom_sheet_grib_manager, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        recyclerView = view.findViewById(R.id.grib_files_list)
        progressBar = view.findViewById(R.id.grib_loading_progress)
        errorMsg = view.findViewById(R.id.grib_error_msg)
        isobarStepSpinner = view.findViewById(R.id.isobar_step_spinner)
        waveToSwitch = view.findViewById(R.id.wave_direction_to_switch)
        
        recyclerView.layoutManager = LinearLayoutManager(context)

        view.findViewById<View>(R.id.btn_sync_signalk_grib)?.setOnClickListener {
            val rest = net.osmand.plus.plugins.nautical.NauticalPlugin.engine?.getRestService()
            val repo = SailingDependencyContainer.gribRepository
            if (rest != null && repo != null) {
                // EB1-08: the preference is the single provider-id source
                // (default "signalk-grib-weather-provider"); the hardcoded
                // literal previously ignored a user-configured id and could
                // disagree with the map layer's fetch, which already reads
                // the preference.
                val app = activity?.application as? OsmandApplication
                val pluginId = app?.settings?.NAUTICAL_GRIB_SIGNALK_PLUGIN_ID?.get()
                    ?: "signalk-grib-weather-provider"
                repo.fetchFromSignalK(rest, pluginId)
            } else {
                val app = activity?.application as? OsmandApplication
                app?.showToastMessage(R.string.nautical_offline_status)
            }
        }

        view.findViewById<View>(R.id.btn_import_grib)?.setOnClickListener {
            importLauncher.launch("*/*")
        }

        setupPlaybackControls(view)
        setupWeatherLayers(view)
        setupSettings()
        observeStatus()
        refreshList()
        refreshPlaybackData()
    }

    private fun setupWeatherLayers(view: View) {
        val app = activity?.application as? OsmandApplication ?: return
        val map = app.osmandMap
        val plugin = net.osmand.plus.plugins.nautical.NauticalPlugin.getInstance()

        // Note: wind barbs / gusts / temperature chips were REMOVED (the
        // toggles were fake functionality back then: the layer ignored
        // them). Honest correction since E63/E64: the GRIB map layer now
        // renders pressure isobars, waves, currents, the E63 conditions
        // labels (this sheet's own switch) and the E64 SST heatmap, so a
        // temperature chip would be meaningful again; re-adding chips is
        // a product decision, not an automatic fix.
        val chipWaves = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_layer_waves)
        val chipPressure = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_layer_pressure)

        // Restore the real persisted layer states.
        chipWaves?.isChecked = app.settings.NAUTICAL_SHOW_GRIB_WAVES.get()
        chipPressure?.isChecked = app.settings.NAUTICAL_SHOW_GRIB_PRESSURE.get()

        // Toggles write the persisted prefs AND force an immediate render-cache
        // rebuild (previously the pref only took effect after a pan debounce).
        val gribLayer = plugin?.layerManager?.oceanographicGribMapLayer
        chipWaves?.setOnCheckedChangeListener { _, checked ->
            app.settings.NAUTICAL_SHOW_GRIB_WAVES.set(checked)
            gribLayer?.invalidateRenderCache()
            map?.refreshMap()
        }
        chipPressure?.setOnCheckedChangeListener { _, checked ->
            app.settings.NAUTICAL_SHOW_GRIB_PRESSURE.set(checked)
            gribLayer?.invalidateRenderCache()
            map?.refreshMap()
        }
    }

    private fun setupPlaybackControls(view: View) {
        txtPlaybackTime = view.findViewById(R.id.txt_grib_playback_time)
        btnPlayPause = view.findViewById(R.id.btn_grib_play_pause)
        btnStepPrev = view.findViewById(R.id.btn_grib_step_prev)
        btnStepNext = view.findViewById(R.id.btn_grib_step_next)
        playbackSeekBar = view.findViewById(R.id.grib_playback_seekbar)
        speedSpinner = view.findViewById(R.id.spinner_grib_playback_speed)

        btnPlayPause?.setOnClickListener {
            togglePlayback()
            it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }

        btnStepPrev?.setOnClickListener {
            stopPlayback()
            stepRelative(-1)
            it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }

        btnStepNext?.setOnClickListener {
            stopPlayback()
            stepRelative(1)
            it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
        }

        playbackSeekBar?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    stopPlayback()
                    applyStep(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })

        // Plain numeric labels — the old "(Slow)/(Normal)/(Fast)/(Rapid)" words
        // were hardcoded English with no i18n and no semantic value.
        val speeds = arrayOf("0.5x", "1.0x", "2.0x", "4.0x")
        val adapter = android.widget.ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, speeds)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        speedSpinner?.adapter = adapter
        speedSpinner?.setSelection(1)

        speedSpinner?.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                playbackDelayMs = when (position) {
                    0 -> 3000L
                    1 -> 1500L
                    2 -> 750L
                    3 -> 400L
                    else -> 1500L
                }
                if (isPlaying) {
                    startPlayback()
                }
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun refreshPlaybackData() {
        val repo = SailingDependencyContainer.gribRepository ?: return
        val grid = repo.gridData
        if (grid != null && grid.timeSteps.isNotEmpty()) {
            timeSteps = grid.timeSteps.sortedBy { it.timestamp }
            baseTimestamp = timeSteps.first().timestamp
            playbackSeekBar?.max = (timeSteps.size - 1).coerceAtLeast(0)
            applyStep(currentStepIndex.coerceIn(0, (timeSteps.size - 1).coerceAtLeast(0)))
        } else {
            txtPlaybackTime?.text = getString(R.string.nautical_grib_no_steps_short)
        }
    }

    private fun togglePlayback() {
        if (isPlaying) stopPlayback() else startPlayback()
    }

    private fun startPlayback() {
        if (timeSteps.isEmpty()) return
        isPlaying = true
        btnPlayPause?.setIconResource(R.drawable.ic_pause)
        playbackJob?.cancel()
        playbackJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive && isPlaying) {
                kotlinx.coroutines.delay(playbackDelayMs)
                val nextIdx = (currentStepIndex + 1) % timeSteps.size
                applyStep(nextIdx)
            }
        }
    }

    private fun stopPlayback() {
        isPlaying = false
        playbackJob?.cancel()
        playbackJob = null
        btnPlayPause?.setIconResource(R.drawable.ic_play_dark)
    }

    private fun stepRelative(offset: Int) {
        if (timeSteps.isEmpty()) return
        val newIdx = (currentStepIndex + offset).coerceIn(0, timeSteps.size - 1)
        applyStep(newIdx)
    }

    private fun applyStep(index: Int) {
        if (timeSteps.isEmpty()) return
        currentStepIndex = index.coerceIn(0, timeSteps.size - 1)
        playbackSeekBar?.progress = currentStepIndex

        val step = timeSteps[currentStepIndex]
        val stepTime = step.timestamp
        val offsetHours = ((stepTime - baseTimestamp) / 3600000L).toInt()

        val formattedDate = timeFormat.format(Date(stepTime))
        val offsetLabel = if (offsetHours >= 0) "+${offsetHours}h" else "${offsetHours}h"
        txtPlaybackTime?.text = "$formattedDate ($offsetLabel)"

        val plugin = net.osmand.plus.plugins.nautical.NauticalPlugin.getInstance()
        plugin?.layerManager?.oceanographicGribMapLayer?.selectedTimestamp = stepTime
        plugin?.application?.osmandMap?.refreshMap()
    }

    override fun onDestroyView() {
        stopPlayback()
        super.onDestroyView()
    }

    private fun setupSettings() {
        val app = activity?.application as? OsmandApplication ?: return
        val settings = app.settings
        
        val steps = arrayOf(1, 2, 4)
        val adapter = android.widget.ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, steps)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        isobarStepSpinner.adapter = adapter
        
        val currentStep = settings.NAUTICAL_GRIB_ISOBAR_STEP.get()
        isobarStepSpinner.setSelection(steps.indexOf(currentStep).coerceAtLeast(0))
        
        isobarStepSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                settings.NAUTICAL_GRIB_ISOBAR_STEP.set(steps[position])
                app.osmandMap?.refreshMap()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        
        waveToSwitch.isChecked = settings.NAUTICAL_GRIB_WAVE_DIRECTION_TO.get()
        waveToSwitch.setOnCheckedChangeListener { _, isChecked ->
            settings.NAUTICAL_GRIB_WAVE_DIRECTION_TO.set(isChecked)
            app.osmandMap?.refreshMap()
        }

        // EB1-04 (E43c, approved pick "wire it"): the GRIB query-throttle
        // toggle, code-built into the settings section (the layout has no
        // slot for it and res is approval-gated). Persisted through the
        // custom-render-property channel because registered preferences live
        // in the read-only OsmandSettings. Canonical-English label until the
        // res batch carries the localized string. The dependency container
        // wires the same preference into repository.isThrottled live.
        val throttlePref = settings.getCustomRenderProperty(
            net.osmand.plus.plugins.nautical.grib.repository.GribRepository.GRIB_THROTTLE_PROP, "false"
        )
        (waveToSwitch.parent as? ViewGroup)?.let { container ->
            // Insert directly after the wave switch so the toggle sits in the
            // settings section instead of at the sheet's very bottom.
            val throttleSwitch = com.google.android.material.switchmaterial.SwitchMaterial(requireContext()).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
                text = getString(R.string.nautical_grib_throttle_queries)
                isChecked = throttlePref.get().toBoolean()
                setOnCheckedChangeListener { _, checked ->
                    throttlePref.set(checked.toString())
                    SailingDependencyContainer.gribRepository?.isThrottled = checked
                }
            }
            container.addView(throttleSwitch, container.indexOfChild(waveToSwitch) + 1)

            // E63: the conditions-labels toggle (the sparse sea/air
            // temperature and precipitation labels on the GRIB overlay),
            // code-built and persisted like the throttle switch above.
            val conditionsPref = settings.getCustomRenderProperty(
                net.osmand.plus.plugins.nautical.grib.repository.GribRepository.GRIB_CONDITIONS_PROP, "true"
            )
            val conditionsSwitch = com.google.android.material.switchmaterial.SwitchMaterial(requireContext()).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
                text = getString(R.string.nautical_grib_conditions_labels)
                isChecked = conditionsPref.get().toBoolean()
                setOnCheckedChangeListener { _, checked ->
                    conditionsPref.set(checked.toString())
                    app.osmandMap?.refreshMap()
                }
            }
            container.addView(conditionsSwitch, container.indexOfChild(throttleSwitch) + 1)

            // E64: the sea-temperature heatmap toggle (the color surface
            // on the GRIB overlay), code-built and persisted like the
            // switches above; opt-in (default off).
            val sstHeatmapPref = settings.getCustomRenderProperty(
                net.osmand.plus.plugins.nautical.grib.repository.GribRepository.SST_HEATMAP_PROP, "false"
            )
            val sstHeatmapSwitch = com.google.android.material.switchmaterial.SwitchMaterial(requireContext()).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
                text = getString(R.string.nautical_grib_sst_heatmap)
                isChecked = sstHeatmapPref.get().toBoolean()
                setOnCheckedChangeListener { _, checked ->
                    sstHeatmapPref.set(checked.toString())
                    app.osmandMap?.refreshMap()
                }
            }
            container.addView(sstHeatmapSwitch, container.indexOfChild(conditionsSwitch) + 1)

            // E69: the wind-speed heatmap toggle, code-built and persisted
            // like the switches above; opt-in (default off).
            val windHeatmapPref = settings.getCustomRenderProperty(
                net.osmand.plus.plugins.nautical.grib.repository.GribRepository.WIND_HEATMAP_PROP, "false"
            )
            val windHeatmapSwitch = com.google.android.material.switchmaterial.SwitchMaterial(requireContext()).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
                text = getString(R.string.nautical_grib_wind_heatmap)
                isChecked = windHeatmapPref.get().toBoolean()
                setOnCheckedChangeListener { _, checked ->
                    windHeatmapPref.set(checked.toString())
                    app.osmandMap?.refreshMap()
                }
            }
            container.addView(windHeatmapSwitch, container.indexOfChild(sstHeatmapSwitch) + 1)

            // res wave 3 (EB1-03, the recorded E43c residual): a settings row
            // for the routing fallback wind speed, code-built like the
            // throttle switch (the layout has no slot for it), persisted
            // through the same custom-render-property channel; tapping opens
            // a numeric input dialog. Reading goes through the plugin's
            // accessor so the default (5.0 m/s) has one semantic everywhere.
            val fallbackRow = android.widget.LinearLayout(requireContext()).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
                val title = android.widget.TextView(requireContext()).apply {
                    text = getString(R.string.nautical_routing_fallback_wind_title)
                }
                fallbackWindSummary = android.widget.TextView(requireContext()).apply {
                    text = getString(
                        R.string.nautical_routing_fallback_wind_current,
                        net.osmand.plus.plugins.nautical.NauticalPlugin.getInstance()?.gribRoutingFallbackWindSpeedMs ?: 5.0
                    )
                }
                addView(title)
                addView(fallbackWindSummary)
                setOnClickListener { showFallbackWindDialog() }
            }
            container.addView(fallbackRow, container.indexOfChild(throttleSwitch) + 1)
        }
    }

    /**
     * res wave 3: the fallback-wind-speed input dialog. A positive finite
     * number is required; everything else is refused with a shake-free no-op
     * (the row keeps its previous value).
     */
    private fun showFallbackWindDialog() {
        val app = activity?.application as? net.osmand.plus.OsmandApplication ?: return
        val plugin = net.osmand.plus.plugins.nautical.NauticalPlugin.getInstance()
        val current = plugin?.gribRoutingFallbackWindSpeedMs ?: 5.0
        val input = android.widget.EditText(requireContext()).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(current.toString())
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.nautical_routing_fallback_wind_title))
            .setMessage(getString(R.string.nautical_routing_fallback_wind_desc))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val parsed = input.text.toString().toDoubleOrNull()
                if (parsed != null && parsed.isFinite() && parsed > 0.0) {
                    app.settings.getCustomRenderProperty(
                        net.osmand.plus.plugins.nautical.NauticalPlugin.GRIB_ROUTING_FALLBACK_WIND_PROP, "5.0"
                    ).set(parsed.toString())
                    fallbackWindSummary?.text = getString(
                        R.string.nautical_routing_fallback_wind_current,
                        plugin?.gribRoutingFallbackWindSpeedMs ?: 5.0
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun observeStatus() {
        val repo = SailingDependencyContainer.gribRepository ?: return
        // res wave 3 (EB1-12 determinate progress): the repository reports the
        // scan/parse fraction; negative keeps the bar indeterminate (the
        // layout now carries the horizontal style + max=100 for this).
        viewLifecycleOwner.lifecycleScope.launch {
            repo.parseProgress.collect { fraction ->
                progressBar.isIndeterminate = fraction < 0f
                if (fraction >= 0f) {
                    progressBar.progress = (fraction.coerceAtMost(1f) * 100f).toInt()
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            repo.status.collect { status ->
                progressBar.visibility = if (status == GribStatus.LOADING) View.VISIBLE else View.GONE
                errorMsg.visibility = if (status == GribStatus.ERROR || status == GribStatus.UNSUPPORTED_EDITION || status == GribStatus.TOO_LARGE) View.VISIBLE else View.GONE

                when (status) {
                    GribStatus.ERROR -> {
                        // EB1-02 (E43a): a failed import now explains itself
                        // with the parser's skip detail instead of a bare
                        // generic string ("unsupported packing: ... x3").
                        // res wave 2: the detail is formatted sheet-side from
                        // the report's STRUCTURED data through localized
                        // strings; the pure report keeps its canonical
                        // English for logs and tests.
                        val detail = repo.importReport.value?.let { localizedSkipDetail(it) }.orEmpty()
                        errorMsg.text = if (detail.isNotEmpty()) {
                            getString(R.string.grib_import_error) + ": " + detail
                        } else {
                            getString(R.string.grib_import_error)
                        }
                    }
                    GribStatus.TOO_LARGE -> {
                        // EB1-01 (E43b, design C): the import-refusal warning,
                        // localized (res wave 2).
                        val report = repo.importReport.value
                        val budgetMb = net.osmand.plus.plugins.nautical.grib.repository.GribRepository.MAX_STEP_FOOTPRINT_BYTES / (1024L * 1024L)
                        errorMsg.text = getString(
                            R.string.nautical_grib_too_large,
                            report?.largestStepFootprintMegabytes() ?: 0L,
                            budgetMb
                        )
                    }
                    GribStatus.UNSUPPORTED_EDITION -> errorMsg.text = getString(R.string.nautical_grib_unsupported_edition)
                    GribStatus.READY -> {
                        refreshList()
                        // EB1-12 (E43a): one-line import summary (steps,
                        // fields, parameters, footprint, skips), formatted
                        // sheet-side from the report's structured data
                        // through localized strings (res wave 2). The
                        // layout's progress bar is indeterminate, so a
                        // determinate parse progress needs the res batch.
                        repo.importReport.value?.let { report ->
                            (activity?.application as? OsmandApplication)?.showToastMessage(localizedImportSummary(report))
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    // res wave 2 (EB1-12/EB1-02 localization): the GribImportReport object
    // stays pure (canonical English, no Android dependencies); the sheet
    // formats its structured data through localized strings. The "key xN"
    // list notation stays locale-neutral because keys are template names,
    // grid template numbers and parameter identifiers.
    private fun localizedImportSummary(report: GribImportReport): String {
        val params = if (report.parameterSteps.isEmpty()) {
            getString(R.string.nautical_grib_summary_no_params)
        } else {
            report.parameterSteps.keys.joinToString(", ")
        }
        val base = getString(R.string.nautical_grib_loaded, report.distinctSteps, report.fieldsDecoded, params)
        val footprint = if (report.decodedFootprintBytes > 0) {
            getString(R.string.nautical_grib_summary_footprint, report.footprintMegabytes())
        } else ""
        val skipped = if (report.totalSkipped > 0) {
            getString(R.string.nautical_grib_summary_skipped, report.totalSkipped)
        } else ""
        return base + footprint + skipped
    }

    private fun localizedSkipDetail(report: GribImportReport): String {
        val parts = mutableListOf<String>()
        if (report.skippedPacking.isNotEmpty()) {
            parts += getString(R.string.nautical_grib_skip_packing, report.skippedPacking.entries.joinToString(", ") { "${it.key} x${it.value}" })
        }
        if (report.skippedGridTemplates.isNotEmpty()) {
            parts += getString(R.string.nautical_grib_skip_grid, report.skippedGridTemplates.entries.joinToString(", ") { "${it.key} x${it.value}" })
        }
        if (report.skippedLevelTypes.isNotEmpty()) {
            parts += getString(R.string.nautical_grib_skip_level, report.skippedLevelTypes.entries.joinToString(", ") { "${it.key} x${it.value}" })
        }
        if (report.unknownParameters.isNotEmpty()) {
            parts += getString(R.string.nautical_grib_skip_unknown, report.unknownParameters.entries.joinToString(", ") { "${it.key} x${it.value}" })
        }
        if (report.duplicateFields.isNotEmpty()) {
            parts += getString(R.string.nautical_grib_skip_duplicate, report.duplicateFields.entries.joinToString(", ") { "${it.key} x${it.value}" })
        }
        if (report.invalidTimestamps > 0) {
            parts += getString(R.string.nautical_grib_skip_invalid_ts, report.invalidTimestamps)
        }
        return parts.joinToString("; ")
    }

    private fun refreshList() {
        viewLifecycleOwner.lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                val app = activity?.application as? OsmandApplication
                val gribDir = app?.getAppPath(net.osmand.plus.plugins.nautical.grib.repository.GribRepository.GRIB_DIR)
                gribDir?.listFiles()?.asSequence()?.sortedByDescending { it.lastModified() }?.toList() ?: emptyList()
            }
            recyclerView.adapter = GribAdapter(files)
        }
    }

    private fun handleImportedUri(uri: android.net.Uri) {
        val app = activity?.application as? OsmandApplication ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val gribDir = app.getAppPath(net.osmand.plus.plugins.nautical.grib.repository.GribRepository.GRIB_DIR)
                if (!gribDir.exists()) gribDir.mkdirs()
                
                val fileName = "imported_${System.currentTimeMillis()}.grb2"
                val destFile = File(gribDir, fileName)
                
                val bytes = context?.contentResolver?.openInputStream(uri)?.use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                    destFile.readBytes()
                } ?: throw Exception("Failed to read imported file")
                
                withContext(Dispatchers.Main) {
                    refreshList()
                    val repo = SailingDependencyContainer.gribRepository
                    repo?.loadGrib(bytes)
                    repo?.gridData?.fileName = destFile.name
                }
            } catch (e: Exception) {
                android.util.Log.e("GribBottomSheet", "Failed to handle imported URI", e)
                withContext(Dispatchers.Main) {
                    errorMsg.visibility = View.VISIBLE
                    errorMsg.text = getString(R.string.grib_import_error)
                }
            }
        }
    }

    inner class GribAdapter(private val items: List<File>) : RecyclerView.Adapter<GribViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GribViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.list_item_grib_file, parent, false)
            return GribViewHolder(v)
        }

        override fun onBindViewHolder(holder: GribViewHolder, position: Int) {
            val file = items[position]
            holder.title.text = file.name
            
            val activeGribFile = SailingDependencyContainer.gribRepository?.gridData?.fileName
            val isActive = file.name == activeGribFile
            holder.activeIndicator.visibility = if (isActive) View.VISIBLE else View.GONE
            holder.itemView.setBackgroundColor(if (isActive) ContextCompat.getColor(holder.itemView.context, R.color.nautical_grib_active_bg) else 0)

            holder.metadataJob?.cancel()
            holder.metadataJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val dateStr = sdf.format(Date(file.lastModified()))
                val sizeKb = file.length() / 1024
                val info = getString(R.string.grib_file_info_format, dateStr, sizeKb)
                withContext(Dispatchers.Main) {
                    holder.subtitle.text = info
                }
            }
            
            holder.itemView.setOnClickListener {
                loadGribFile(file)
            }
            
            holder.deleteBtn.setOnClickListener {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.shared_string_delete)
                    .setMessage(getString(R.string.nautical_delete_grib_confirm, file.name))
                    .setPositiveButton(R.string.shared_string_yes) { _, _ ->
                        file.delete()
                        refreshList()
                    }
                    .setNegativeButton(R.string.shared_string_no, null)
                    .showWithNightTreatment()
            }
        }

        override fun getItemCount(): Int = items.size
    }

    private fun loadGribFile(file: File) {
        val repo = SailingDependencyContainer.gribRepository
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bytes = file.readBytes()
                withContext(Dispatchers.Main) {
                    repo?.loadGrib(bytes)
                    repo?.gridData?.fileName = file.name
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    errorMsg.visibility = View.VISIBLE
                    errorMsg.text = getString(R.string.grib_import_error)
                }
            }
        }
    }

    class GribViewHolder(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(R.id.grib_file_title)
        val subtitle: TextView = v.findViewById(R.id.grib_file_subtitle)
        val activeIndicator: View = v.findViewById(R.id.grib_active_indicator)
        val deleteBtn: View = v.findViewById(R.id.btn_delete_grib)
        var metadataJob: kotlinx.coroutines.Job? = null
    }

    override fun onStart() {
        super.onStart()
        // Dialog windows escape the map activity red filter; apply the shared
        // night treatment (red filter + dimmed brightness) to this sheet.
        NauticalNightWindowHelper.applyToDialog(dialog)
        (dialog as? BottomSheetDialog)?.let { sheetDialog ->
            sheetDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bottomSheet ->
                val behavior = BottomSheetBehavior.from(bottomSheet)
                val metrics = resources.displayMetrics
                behavior.maxHeight = (metrics.heightPixels * 0.8).toInt()
                behavior.peekHeight = (metrics.heightPixels * 0.5).toInt()
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
    }
}
