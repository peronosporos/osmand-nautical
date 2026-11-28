package net.osmand.plus.plugins.nautical.ui.polar

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R
import net.osmand.plus.base.bottomsheetmenu.BaseBottomSheetItem
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.ui.NauticalColorResolver
import net.osmand.plus.plugins.nautical.ui.NauticalSemanticColor
import net.osmand.plus.plugins.nautical.ui.editor.PolarCurveCanvasView
import net.osmand.plus.plugins.nautical.ui.widgets.BaseNauticalBottomSheet
import java.util.Locale

/**
 * Process-level store so recorded scatter points and the recording flag
 * survive dismissing the sheet (previously the "save" toasted success while
 * the data was silently discarded with the fragment).
 *
 * Sampling also lives HERE, on the plugin scope, not in the sheet: the
 * recorder previously collected points only while its view existed, so the
 * "Recording" status it showed on reopen was not honest about the dismissed
 * window (no points were gathered while the sheet was closed). Recording
 * now continues across dismissal, matching what the flag and toasts claim.
 */
internal object PolarScatterStore {
	val points = mutableListOf<Pair<Double, Double>>()
	var isRecording = false
		private set
	const val MAX_POINTS = 500
	private var collectJob: kotlinx.coroutines.Job? = null

	fun setRecording(active: Boolean) {
		isRecording = active
		if (active) startCollecting() else stopCollecting()
	}

	/**
	 * Restart the sampling loop if the flag says recording but the loop died
	 * (e.g. the plugin scope was torn down and re-created while the flag
	 * survived in this process-level store).
	 */
	fun ensureCollecting() {
		if (isRecording) startCollecting()
	}

	private fun startCollecting() {
		if (collectJob?.isActive == true) return
		val scope = NauticalPlugin.getInstance()?.pluginScope ?: return
		collectJob = scope.launch {
			NauticalPlugin.engine?.marineStateFlow?.collectLatest { state ->
				val sample = PolarScatterSampler.sample(state.trueWindAngle, state.speedOverGround)
				if (sample != null) {
					PolarScatterSampler.append(points, sample, MAX_POINTS)
				}
			}
		}
	}

	private fun stopCollecting() {
		collectJob?.cancel()
		collectJob = null
	}
}

class PolarRecorderBottomSheet : BaseNauticalBottomSheet() {

    private var isRecording = false
    private val recordedScatterPoints = PolarScatterStore.points
    private var showScatterOverlay = true

    override fun createMenuItems(savedInstanceState: Bundle?) {
        addTitleItem(getString(R.string.nautical_polar_recorder_title))

        val themedCtx = net.osmand.plus.utils.UiUtilities.getThemedContext(requireContext(), nightMode)
        val customView = LayoutInflater.from(themedCtx).inflate(R.layout.bottom_sheet_polar_recorder, null)

        val app = requireContext().applicationContext as net.osmand.plus.OsmandApplication
        val isNightVision = NauticalPlugin.isNightVision(app)

        val txtStatus = customView.findViewById<TextView>(R.id.txt_polar_rec_status)
        val txtSampleCount = customView.findViewById<TextView>(R.id.txt_polar_sample_count)
        val txtActiveProfile = customView.findViewById<TextView>(R.id.txt_polar_active_profile)
        val polarCanvas = customView.findViewById<PolarCurveCanvasView>(R.id.polar_canvas_view)
        val switchScatter = customView.findViewById<SwitchCompat>(R.id.switch_scatter_overlay)
        val btnToggleRec = customView.findViewById<MaterialButton>(R.id.btn_toggle_recording)
        val btnStopAndSave = customView.findViewById<MaterialButton>(R.id.btn_stop_and_save)
        val btnDownload = customView.findViewById<MaterialButton>(R.id.btn_download_server_polar)

        if (isNightVision) {
            customView.setBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_bg))
            customView.findViewById<View>(R.id.drag_handle)?.setBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_muted))
            customView.findViewById<com.google.android.material.card.MaterialCardView>(R.id.card_polar_header)?.apply {
                setCardBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_bg))
                strokeColor = ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary)
            }
            customView.findViewById<com.google.android.material.card.MaterialCardView>(R.id.card_polar_canvas)?.apply {
                setCardBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_bg))
                strokeColor = ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary)
            }
            customView.findViewById<TextView>(R.id.txt_polar_title)?.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            customView.findViewById<TextView>(R.id.txt_scatter_overlay_label)?.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            txtSampleCount.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_data))
            txtActiveProfile.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_data))
            btnStopAndSave.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            btnDownload.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_data))
        }

        val activeColor = if (isNightVision) ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary) else ContextCompat.getColor(themedCtx, R.color.nautical_status_green)
        val idleColor = if (isNightVision) ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_muted) else NauticalColorResolver.getColor(themedCtx, NauticalSemanticColor.SECONDARY)

        fun updateRecordingUi() {
            if (isRecording) {
                txtStatus.text = getString(R.string.nautical_polar_rec_status_recording)
                txtStatus.setTextColor(activeColor)
                btnToggleRec.text = getString(R.string.nautical_polar_stop_recording)
                btnToggleRec.setIconResource(R.drawable.ic_action_rec_stop)
                btnToggleRec.backgroundTintList = ColorStateList.valueOf(if (isNightVision) ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_recording) else ContextCompat.getColor(themedCtx, R.color.color_warning))
            } else {
                txtStatus.text = getString(R.string.nautical_polar_rec_status_idle)
                txtStatus.setTextColor(idleColor)
                btnToggleRec.text = getString(R.string.nautical_polar_start_recording)
                btnToggleRec.setIconResource(R.drawable.ic_action_rec_start)
                btnToggleRec.backgroundTintList = if (isNightVision) ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_recording_idle)) else null
            }
            txtSampleCount.text = getString(R.string.nautical_polar_samples_count, recordedScatterPoints.size)
            if (showScatterOverlay) {
                polarCanvas.rawPoints = recordedScatterPoints.toList()
            } else {
                polarCanvas.rawPoints = emptyList()
            }
        }

        switchScatter.setOnCheckedChangeListener { _, isChecked ->
            showScatterOverlay = isChecked
            polarCanvas.rawPoints = if (isChecked) recordedScatterPoints.toList() else emptyList()
        }

        btnToggleRec.setOnClickListener {
            PolarScatterStore.setRecording(!isRecording)
            isRecording = PolarScatterStore.isRecording
            updateRecordingUi()
            val msgRes = if (isRecording) R.string.nautical_polar_rec_toast_started else R.string.nautical_polar_rec_toast_paused
            NauticalPlugin.getInstance()?.application?.showToastMessage(msgRes)
        }

        btnStopAndSave.setOnClickListener {
            PolarScatterStore.setRecording(false)
            isRecording = false
            updateRecordingUi()
            saveScatterToCsv()
        }

        btnDownload.setOnClickListener {
            SailingDependencyContainer.performanceRepository?.fetchPolars()
            NauticalPlugin.getInstance()?.application?.showToastMessage(getString(net.osmand.plus.R.string.nautical_toast_polars_syncing))
        }

        // Observe active polar profile for canvas curve
        val repo = SailingDependencyContainer.performanceRepository
        if (repo != null) {
            viewLifecycleOwner.lifecycleScope.launch {
                repo.activePolarProfile.collectLatest { profile ->
                    if (profile != null) {
                        txtActiveProfile.text = getString(R.string.nautical_polar_active_profile_label, profile.name)
                        val curvePoints = mutableListOf<Pair<Double, Double>>()
                        val twsList = profile.tws
                        val twaList = profile.twa
                        val speeds = profile.speeds
                        if (twsList != null && twaList != null && speeds != null && speeds.isNotEmpty()) {
                            val nominalTws = 16.0
                            val twsIdx = twsList.indexOfFirst { it >= nominalTws }.let { if (it <= 0) 0 else it.coerceAtMost(speeds.size - 1) }
                            val speedRow = speeds[twsIdx]
                            twaList.forEachIndexed { i, angleDeg ->
                                if (i < speedRow.size) {
                                    curvePoints.add(Pair(angleDeg, speedRow[i]))
                                }
                            }
                        }
                        polarCanvas.smoothedPoints = curvePoints
                    } else {
                        txtActiveProfile.text = getString(R.string.nautical_polar_profile_standard)
                    }
                }
            }
        }

        // Live UI refresh while the sheet is open. Sampling itself runs in
        // PolarScatterStore, so recording continues when the sheet is dismissed.
        viewLifecycleOwner.lifecycleScope.launch {
            NauticalPlugin.engine?.marineStateFlow?.collectLatest { _ ->
                if (isRecording) {
                    txtSampleCount.text = getString(R.string.nautical_polar_samples_count, recordedScatterPoints.size)
                    if (showScatterOverlay) {
                        polarCanvas.rawPoints = recordedScatterPoints.toList()
                    }
                }
            }
        }

        isRecording = PolarScatterStore.isRecording
        PolarScatterStore.ensureCollecting()
        updateRecordingUi()
        items.add(BaseBottomSheetItem.Builder().setCustomView(customView).create())
    }

    private fun saveScatterToCsv() {
        val app = NauticalPlugin.getInstance()?.application ?: return
        if (recordedScatterPoints.isEmpty()) {
            app.showToastMessage(R.string.nautical_polar_save_failed)
            return
        }
        try {
            val dir = app.getExternalFilesDir(null) ?: app.filesDir
            val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val file = java.io.File(dir, "polar_scatter_$stamp.csv")
            file.writeText("twa_deg,boatspeed_kn\n" +
                recordedScatterPoints.joinToString("\n") { "%.1f,%.2f".format(java.util.Locale.US, it.first, it.second) })
            app.showToastMessage(app.getString(R.string.nautical_polar_saved_local_fmt, file.name))
        } catch (e: Exception) {
            net.osmand.PlatformUtil.getLog(PolarRecorderBottomSheet::class.java).error("Nautical: polar scatter save failed: ${e.message}")
            app.showToastMessage(R.string.nautical_polar_save_failed)
        }
    }

    companion object {
        const val TAG = "PolarRecorderBottomSheet"

        fun show(fragmentManager: FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                PolarRecorderBottomSheet().show(fragmentManager, TAG)
            }
        }
    }
}
