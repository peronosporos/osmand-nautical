package net.osmand.plus.plugins.nautical.raster

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.base.BaseMaterialBottomSheetDialogFragment
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType

class MarineRasterSettingsControl : BaseMaterialBottomSheetDialogFragment() {

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = inflater.inflate(R.layout.bottom_sheet_marine_raster_control, container, false)
        val app = requireActivity().application as OsmandApplication
        val settings = app.settings

        val toggle = view.findViewById<SwitchCompat>(R.id.raster_toggle)
        toggle.isChecked = settings.NAUTICAL_SHOW_RASTER_CHARTS.get()
        toggle.setOnCheckedChangeListener { _, isChecked ->
            settings.NAUTICAL_SHOW_RASTER_CHARTS.set(isChecked)
            app.osmandMap.refreshMap()
        }

        val seekBar = view.findViewById<SeekBar>(R.id.opacity_seekbar)
        val percentText = view.findViewById<TextView>(R.id.opacity_percent)
        
        val currentOpacity = settings.NAUTICAL_RASTER_CHARTS_OPACITY.get()
        seekBar.progress = currentOpacity
        percentText.text = "${(currentOpacity * 100 / 255)}%"

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                percentText.text = "${(progress * 100 / 255)}%"
                if (fromUser) {
                    settings.NAUTICAL_RASTER_CHARTS_OPACITY.set(progress)
                    app.osmandMap.refreshMap()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Blend mode was a dead toggle (checked a fixed button, persisted
        // nothing). Now it round-trips a real setting consumed by the layer.
        val blendGroup = view.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.raster_blend_group)
        val blendSelection = when (settings.NAUTICAL_RASTER_CHARTS_BLEND.get()) {
            1 -> R.id.btn_blend_multiply
            2 -> R.id.btn_blend_overlay
            else -> R.id.btn_blend_normal
        }
        blendGroup?.check(blendSelection)
        blendGroup?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                settings.NAUTICAL_RASTER_CHARTS_BLEND.set(
                    when (checkedId) {
                        R.id.btn_blend_multiply -> 1
                        R.id.btn_blend_overlay -> 2
                        else -> 0
                    }
                )
                view.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                app.osmandMap.refreshMap()
            }
        }

        // E61: the Signal K chart picker row, code-built exactly like the
        // E49 fallback-wind settings row (the layout file stays untouched;
        // the layout has no slot for it). Shows the current selection;
        // tapping loads the server's chart list and opens a single-choice
        // picker persisted through the custom-render-property channel the
        // PMTiles layer reads.
        val chartSummary = android.widget.TextView(requireContext()).apply {
            text = chartSummaryText()
        }
        val chartRow = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (12 * resources.displayMetrics.density).toInt() }
            val title = android.widget.TextView(requireContext()).apply {
                text = getString(R.string.nautical_sk_chart_picker_title)
            }
            addView(title)
            addView(chartSummary)
            setOnClickListener {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                viewLifecycleOwner.lifecycleScope.launch { showChartPicker(chartSummary) }
            }
        }
        (view as? ViewGroup)?.let { root ->
            val manageBtn = view.findViewById<View>(R.id.manage_btn)
            val insertAt = manageBtn?.let { root.indexOfChild(it) } ?: root.childCount
            root.addView(chartRow, insertAt)
        }

        view.findViewById<View>(R.id.manage_btn)?.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
            dismiss()
            BaseSettingsFragment.showInstance(requireActivity(), SettingsScreenType.MARINE_RASTER_MANAGER)
        }

        return view
    }

    /**
     * E61: loads the Signal K chart list (charts publishing a tilemapUrl)
     * and shows the single-choice picker; the Automatic entry keeps the
     * pre-E61 first-chart fallback. An empty list (or a fetch failure)
     * shows the localized none-available toast instead of an empty
     * dialog.
     */
    private suspend fun showChartPicker(summary: TextView) {
        val app = requireActivity().application as OsmandApplication
        val charts = try {
            NauticalPlugin.engine?.getRestService()?.getCharts()?.body()?.values
                ?.filter { !it.tilemapUrl.isNullOrBlank() }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        if (charts.isEmpty()) {
            android.widget.Toast.makeText(
                requireContext(), getString(R.string.nautical_sk_chart_none), android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        val current = selectedChartUrl()
        val labels = arrayOf(getString(R.string.nautical_sk_chart_auto)) +
            charts.map { it.name ?: it.identifier }.toTypedArray()
        val checkedIndex = if (current.isBlank()) 0 else {
            val i = charts.indexOfFirst { it.tilemapUrl == current }
            if (i >= 0) i + 1 else 0
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.nautical_sk_chart_picker_title))
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val url = if (which == 0) "" else charts[which - 1].tilemapUrl!!
                app.settings.getCustomRenderProperty(SignalKPmtilesLayer.SK_PMTILES_CHART_PROP, "").set(url)
                summary.text = chartSummaryText()
                app.osmandMap.refreshMap()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * E61: the persisted selection shown on the row: the automatic
     * fallback text, or the archive's file name from the chosen URL
     * (the chart's display name needs the server list, which the row
     * does not fetch just to label itself).
     */
    private fun chartSummaryText(): String {
        val url = selectedChartUrl()
        return if (url.isBlank()) getString(R.string.nautical_sk_chart_auto)
        else url.substringAfterLast('/')
    }

    private fun selectedChartUrl(): String {
        val app = requireActivity().application as OsmandApplication
        return try {
            app.settings.getCustomRenderProperty(SignalKPmtilesLayer.SK_PMTILES_CHART_PROP, "").get()
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        const val TAG = "MarineRasterSettingsControl"

        fun show(fragmentManager: androidx.fragment.app.FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                MarineRasterSettingsControl().show(fragmentManager, TAG)
            }
        }
    }
}
