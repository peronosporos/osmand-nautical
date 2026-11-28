package net.osmand.plus.plugins.nautical.ui.widgets

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R
import net.osmand.plus.base.bottomsheetmenu.BaseBottomSheetItem
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.ConnectionStatus
import net.osmand.plus.plugins.nautical.engine.MarineState
import net.osmand.plus.plugins.nautical.ui.HeadingArcView
import net.osmand.plus.plugins.nautical.ui.HeadingErrorLinearView
import net.osmand.plus.plugins.nautical.ui.NauticalTouchGuard
import net.osmand.plus.plugins.nautical.ui.RudderView
import net.osmand.plus.plugins.nautical.ui.SlideToConfirmView
import net.osmand.plus.settings.enums.VesselType
import net.osmand.plus.track.GpxDialogs
import java.util.Locale
import kotlin.math.abs

class NauticalPilotBottomSheet : BaseNauticalBottomSheet() {

    private lateinit var pilotRoot: LinearLayout
    private lateinit var bottomSheetHandle: View
    private lateinit var txtPilotTitle: TextView
    private lateinit var badgePilotMode: TextView
    private lateinit var btnSettingsGear: ImageButton
    private lateinit var modeToggleGroup: MaterialButtonToggleGroup
    private lateinit var stopBtn: MaterialButton
    private lateinit var compassBtn: MaterialButton
    private lateinit var windBtn: MaterialButton
    private lateinit var routeBtn: MaterialButton
    private lateinit var modeButtons: Array<MaterialButton>

    private lateinit var steeringCard: MaterialCardView
    private lateinit var errorLinear: HeadingErrorLinearView
    private lateinit var minus10Btn: MaterialButton
    private lateinit var minus1Btn: MaterialButton
    private lateinit var plus1Btn: MaterialButton
    private lateinit var plus10Btn: MaterialButton
    private lateinit var arcView: HeadingArcView
    private lateinit var predictiveActiveImg: ImageView
    private lateinit var rudderView: RudderView

    private lateinit var tacticalActionsRow: LinearLayout
    private lateinit var tackPortBtn: MaterialButton
    private lateinit var lockBtn: MaterialButton
    private lateinit var btnExpandManeuvers: MaterialButton
    private lateinit var tackStbdBtn: MaterialButton

    private lateinit var layoutSecondaryManeuvers: LinearLayout
    private lateinit var layoutSecondaryRow3: View
    private lateinit var layoutSecondaryRow4: View
    private lateinit var layoutSecondaryRow5: View
    private lateinit var layoutSecondaryRow6: View
    private lateinit var layoutSecondaryRow7: View
    private lateinit var btnManeuverSec1: MaterialButton
    private lateinit var btnManeuverSec2: MaterialButton
    private lateinit var btnManeuverSec3: MaterialButton
    private lateinit var btnManeuverSec4: MaterialButton
    private lateinit var btnManeuverSec5: MaterialButton
    private lateinit var btnManeuverSec6: MaterialButton
    private lateinit var btnManeuverSec7: MaterialButton
    private lateinit var btnManeuverSec8: MaterialButton
    private lateinit var btnManeuverSec9: MaterialButton
    private lateinit var btnManeuverSec10: MaterialButton
    private lateinit var btnManeuverSec11: MaterialButton
    private lateinit var btnManeuverSec12: MaterialButton
    private lateinit var btnManeuverSec13: MaterialButton
    private lateinit var btnManeuverSec14: MaterialButton

    private lateinit var layoutEmbeddedConfirmation: LinearLayout
    private lateinit var layoutManeuverTargetSetup: LinearLayout
    private lateinit var txtManeuverTitle: TextView
    private lateinit var txtManeuverTargetDeg: TextView
    private lateinit var btnManeuverDegMinus: MaterialButton
    private lateinit var btnManeuverDegPlus: MaterialButton
    private lateinit var btnCancelEmbeddedConfirmation: MaterialButton
    private lateinit var embeddedSlideConfirm: SlideToConfirmView

    private lateinit var btnDisengageStandby: MaterialButton

    private var confirmationJob: Job? = null
    private var maneuverHelper: AutopilotBottomSheetHelper? = null

    private var pendingRequest: PilotManeuverRequest? = null
    private var isCourseLocked = false
    private var pendingTargetHeading: Int? = null
    private var pendingManeuverTitle: String = ""

    companion object {
        const val TAG = "NauticalPilotBottomSheet"
        private const val KEY_PENDING_MANEUVER = "pilot_pending_maneuver"

        @JvmStatic
        fun newInstance(): NauticalPilotBottomSheet {
            return NauticalPilotBottomSheet()
        }

        fun show(fragmentManager: androidx.fragment.app.FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                NauticalPilotBottomSheet().show(fragmentManager, TAG)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // A maneuver confirmation in progress is re-derivable from its
        // identity plus the user-adjusted target heading, so a rotation no
        // longer silently cancels an armed maneuver.
        pendingRequest?.let { request ->
            outState.putString(
                KEY_PENDING_MANEUVER,
                PilotPendingManeuver(
                    isPrimary = request.isPrimary,
                    kind = request.kind,
                    isPort = request.isPort,
                    targetHeading = pendingTargetHeading
                ).encode()
            )
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.setCancelable(true)
        dialog?.setCanceledOnTouchOutside(true)
    }

    override fun createMenuItems(savedInstanceState: Bundle?) {
        val engine = NauticalPlugin.engine
        val autopilot = NauticalPlugin.autopilot
        val plugin = NauticalPlugin.getInstance()

        if (engine == null || autopilot == null) {
            // Previously this sheet dismissed itself silently when the
            // SignalK engine was not initialized, leaving the user with
            // no feedback at all. Show the requirement and offer the
            // setup wizard instead.
            addRequirementsView()
            return
        }

        val themedContext = net.osmand.plus.utils.UiUtilities.getThemedContext(requireContext(), nightMode)
        val customView = LayoutInflater.from(themedContext).inflate(R.layout.nautical_pilot_bottom_sheet, null)

        pilotRoot = customView.findViewById(R.id.pilot_root)
        bottomSheetHandle = customView.findViewById(R.id.bottom_sheet_handle)
        txtPilotTitle = customView.findViewById(R.id.txt_pilot_title)
        badgePilotMode = customView.findViewById(R.id.badge_pilot_mode)
        btnSettingsGear = customView.findViewById(R.id.btn_settings_gear)

        modeToggleGroup = customView.findViewById(R.id.mode_toggle_group)
        stopBtn = customView.findViewById(R.id.btn_mode_stop)
        compassBtn = customView.findViewById(R.id.btn_mode_compass)
        windBtn = customView.findViewById(R.id.btn_mode_wind)
        routeBtn = customView.findViewById(R.id.btn_mode_route)
        modeButtons = arrayOf(compassBtn, windBtn, routeBtn, stopBtn)

        steeringCard = customView.findViewById(R.id.steering_card)
        errorLinear = customView.findViewById(R.id.heading_error_linear)
        minus10Btn = customView.findViewById(R.id.btn_minus_10)
        minus1Btn = customView.findViewById(R.id.btn_minus_1)
        plus1Btn = customView.findViewById(R.id.btn_plus_1)
        plus10Btn = customView.findViewById(R.id.btn_plus_10)
        arcView = customView.findViewById(R.id.heading_arc_view)
        predictiveActiveImg = customView.findViewById(R.id.img_predictive_active)
        rudderView = customView.findViewById(R.id.rudder_view)

        tacticalActionsRow = customView.findViewById(R.id.tactical_actions_row)
        tackPortBtn = customView.findViewById(R.id.btn_tack_port)
        lockBtn = customView.findViewById(R.id.btn_lock_unlock)
        btnExpandManeuvers = customView.findViewById(R.id.btn_expand_maneuvers)
        tackStbdBtn = customView.findViewById(R.id.btn_tack_stbd)

        layoutSecondaryManeuvers = customView.findViewById(R.id.layout_secondary_maneuvers)
        btnManeuverSec1 = customView.findViewById(R.id.btn_maneuver_secondary_1)
        btnManeuverSec2 = customView.findViewById(R.id.btn_maneuver_secondary_2)
        btnManeuverSec3 = customView.findViewById(R.id.btn_maneuver_secondary_3)
        btnManeuverSec4 = customView.findViewById(R.id.btn_maneuver_secondary_4)
        layoutSecondaryRow3 = customView.findViewById(R.id.layout_secondary_row_3)
        btnManeuverSec5 = customView.findViewById(R.id.btn_maneuver_secondary_5)
        btnManeuverSec6 = customView.findViewById(R.id.btn_maneuver_secondary_6)
        layoutSecondaryRow4 = customView.findViewById(R.id.layout_secondary_row_4)
        btnManeuverSec7 = customView.findViewById(R.id.btn_maneuver_secondary_7)
        btnManeuverSec8 = customView.findViewById(R.id.btn_maneuver_secondary_8)
        layoutSecondaryRow5 = customView.findViewById(R.id.layout_secondary_row_5)
        btnManeuverSec9 = customView.findViewById(R.id.btn_maneuver_secondary_9)
        btnManeuverSec10 = customView.findViewById(R.id.btn_maneuver_secondary_10)
        layoutSecondaryRow6 = customView.findViewById(R.id.layout_secondary_row_6)
        btnManeuverSec11 = customView.findViewById(R.id.btn_maneuver_secondary_11)
        btnManeuverSec12 = customView.findViewById(R.id.btn_maneuver_secondary_12)
        layoutSecondaryRow7 = customView.findViewById(R.id.layout_secondary_row_7)
        btnManeuverSec13 = customView.findViewById(R.id.btn_maneuver_secondary_13)
        btnManeuverSec14 = customView.findViewById(R.id.btn_maneuver_secondary_14)

        layoutEmbeddedConfirmation = customView.findViewById(R.id.layout_embedded_confirmation)
        layoutManeuverTargetSetup = customView.findViewById(R.id.layout_maneuver_target_setup)
        txtManeuverTitle = customView.findViewById(R.id.txt_maneuver_title)
        txtManeuverTargetDeg = customView.findViewById(R.id.txt_maneuver_target_deg)
        btnManeuverDegMinus = customView.findViewById(R.id.btn_maneuver_deg_minus)
        btnManeuverDegPlus = customView.findViewById(R.id.btn_maneuver_deg_plus)
        btnCancelEmbeddedConfirmation = customView.findViewById(R.id.btn_cancel_embedded_confirmation)
        embeddedSlideConfirm = customView.findViewById(R.id.embedded_slide_confirm)

        btnDisengageStandby = customView.findViewById(R.id.btn_disengage_standby)

        btnCancelEmbeddedConfirmation.setOnClickListener {
            hideEmbeddedConfirmation()
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }

        btnManeuverDegMinus.setOnClickListener {
            pendingTargetHeading?.let { cur ->
                val newH = (((cur - 5) % 360) + 360) % 360
                pendingTargetHeading = newH
                updateEmbeddedTargetDisplay()
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }

        btnManeuverDegPlus.setOnClickListener {
            pendingTargetHeading?.let { cur ->
                val newH = (((cur + 5) % 360) + 360) % 360
                pendingTargetHeading = newH
                updateEmbeddedTargetDisplay()
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }

        // Settings gear button
        btnSettingsGear.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (!parentFragmentManager.isStateSaved) {
                NauticalAdvancedSettingsBottomSheet.newInstance().show(parentFragmentManager, "advanced_settings")
            }
        }

        // Lock course touch guard
        isCourseLocked = app.settings.NAUTICAL_LOCK_TOUCH_DURING_MANEUVERS.get()
        updateLockButton()

        lockBtn.setOnClickListener {
            isCourseLocked = !isCourseLocked
            app.settings.NAUTICAL_LOCK_TOUCH_DURING_MANEUVERS.set(isCourseLocked)
            updateLockButton()
            val msgRes = if (isCourseLocked) R.string.nautical_touch_lock_active else R.string.nautical_lock_course
            app.showToastMessage(msgRes)
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }

        btnExpandManeuvers.setOnClickListener {
            val willShow = layoutSecondaryManeuvers.visibility != View.VISIBLE
            layoutSecondaryManeuvers.visibility = if (willShow) View.VISIBLE else View.GONE
            btnExpandManeuvers.setIconResource(
                if (willShow) R.drawable.ic_action_arrow_drop_up else R.drawable.ic_action_arrow_drop_down
            )
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }

        // stopBtn is handled by modeToggleGroup.addOnButtonCheckedListener below
        // (a dedicated listener would double-fire stopNavigation + speakMode).

        btnDisengageStandby.setOnClickListener {
            autopilot.stopNavigation()
            speakMode("STANDBY")
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            syncUiWithState()
        }

        modeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                when (checkedId) {
                    R.id.btn_mode_compass -> {
                        autopilot.setAutopilotMode("auto")
                        speakMode("AUTO")
                    }
                    R.id.btn_mode_wind -> {
                        autopilot.setAutopilotMode("wind")
                        speakMode("AWA")
                    }
                    R.id.btn_mode_route -> {
                        if (engine.isFollowingRoute) {
                            autopilot.setAutopilotMode("track")
                            speakMode("TRACK")
                        } else {
                            // Route mode needs a track: explain the flow
                            // before opening the file picker, which otherwise
                            // appears without any context.
                            app.showToastMessage(R.string.nautical_pilot_route_pick_gpx)
                            GpxDialogs.selectGPXFile(
                                requireActivity(), false, false,
                                { result ->
                                    if (!result.isNullOrEmpty()) {
                                        val gpx = result[0]
                                        val points = mutableListOf<Pair<Double, Double>>()
                                        gpx.tracks.forEach { track ->
                                            track.segments.forEach { segment ->
                                                segment.points.forEach { pt ->
                                                    points.add(Pair(pt.lat, pt.lon))
                                                }
                                            }
                                        }
                                        if (points.isNotEmpty()) {
                                            engine.loadRoute(points)
                                            autopilot.setAutopilotMode("track")
                                            speakMode("TRACK")
                                        }
                                    }
                                    true
                                },
                                nightMode,
                            )
                        }
                    }
                    R.id.btn_mode_stop -> {
                        autopilot.stopNavigation()
                        speakMode("STANDBY")
                    }
                }
                customView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                syncUiWithState()
            }
        }

        // Tactile Stepped Nudge Buttons
        minus10Btn.setOnClickListener {
            autopilot.adjustHeading(-10.0)
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        minus1Btn.setOnClickListener {
            autopilot.adjustHeading(-1.0)
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        plus1Btn.setOnClickListener {
            autopilot.adjustHeading(1.0)
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        plus10Btn.setOnClickListener {
            autopilot.adjustHeading(10.0)
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }

        // Tactical Maneuver Actions with Pre-activation Target Heading Setup.
        // Button order and labels come from PilotManeuverCatalog.
        val secondaryButtons = listOf(
            btnManeuverSec1, btnManeuverSec2, btnManeuverSec3, btnManeuverSec4,
            btnManeuverSec5, btnManeuverSec6, btnManeuverSec7, btnManeuverSec8,
            btnManeuverSec9, btnManeuverSec10, btnManeuverSec11, btnManeuverSec12,
            btnManeuverSec13, btnManeuverSec14
        )
        val secondaryRows = listOf(
            layoutSecondaryRow3, layoutSecondaryRow4, layoutSecondaryRow5,
            layoutSecondaryRow6, layoutSecondaryRow7
        )
        val helper = AutopilotBottomSheetHelper(
            sheet = this,
            tackPortBtn = tackPortBtn,
            tackStbdBtn = tackStbdBtn,
            secondaryButtons = secondaryButtons,
            secondaryRows = secondaryRows,
            onInitiateManeuver = { request ->
                showEmbeddedConfirmation(request)
            }
        )
        maneuverHelper = helper

        tackPortBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val state = NauticalPlugin.engine?.getCurrentState()
            helper.handlePrimaryManeuver(settings.NAUTICAL_VESSEL_TYPE.get(), state, isPort = true)
        }
        tackStbdBtn.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val state = NauticalPlugin.engine?.getCurrentState()
            helper.handlePrimaryManeuver(settings.NAUTICAL_VESSEL_TYPE.get(), state, isPort = false)
        }

        // Secondary maneuver buttons are data-bound to the catalog: the
        // button index maps to the catalog entry for the current vessel type.
        secondaryButtons.forEachIndexed { index, btn ->
            btn.setOnClickListener {
                val state = NauticalPlugin.engine?.getCurrentState()
                val kind = PilotManeuverCatalog.secondaryManeuvers(settings.NAUTICAL_VESSEL_TYPE.get()).getOrNull(index)?.kind
                if (kind != null) {
                    helper.handleSecondaryManeuver(kind, state)
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }
        }

        updateManeuverButtons()

        // Continuous Heading / Wind Angle Slider Callbacks
        arcView.onHeadingChanged = { newHeading ->
            autopilot.setTargetHeading(newHeading.toDouble())
        }
        arcView.onHeadingCommitted = { newHeading ->
            autopilot.setTargetHeading(newHeading.toDouble())
            syncUiWithState()
        }
        arcView.onWindAngleChanged = { newAngle ->
            autopilot.setTargetWindAngle(newAngle.toDouble())
            syncUiWithState()
        }

        // Center Click: Set current vessel heading as target
        arcView.onCenterClicked = {
            val state = NauticalPlugin.engine?.getCurrentState()
            state?.let { s ->
                val reference = app.settings.NAUTICAL_HEADING_REFERENCE.get()
                val actualDeg = if (reference == net.osmand.plus.settings.enums.HeadingReference.MAGNETIC) {
                    s.headingMagnetic?.let { h ->
                        val deg = Math.toDegrees(h)
                        autopilot.setTargetHeading(deg)
                        NauticalPlugin.engine?.setAutopilotHeadingMagnetic(h)
                        deg
                    }
                } else {
                    s.headingTrue?.let { h ->
                        val deg = Math.toDegrees(h)
                        autopilot.setTargetHeading(deg)
                        NauticalPlugin.engine?.setAutopilotHeading(h)
                        deg
                    }
                }
                actualDeg?.let { plugin?.speakHeading(it.toInt()) }
                customView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }

        // Reset course deviation error on linear scale click
        errorLinear.setOnClickListener {
            val state = NauticalPlugin.engine?.getCurrentState()
            state?.headingTrue?.let { hdg ->
                NauticalPlugin.autopilot?.setTargetHeading(Math.toDegrees(hdg))
                app.showToastMessage(R.string.nautical_course_reset)
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }

        // Apply touch guard to arc view
        NauticalTouchGuard.apply(arcView, isLockedCheck = { isCourseLocked })

        // Initial styling
        arcView.setNightMode(nightMode)
        errorLinear.setNightMode(nightMode)
        rudderView.setNightMode(nightMode)

        // Bind StateFlow
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                NauticalPlugin.engine?.dataBroker?.visualState
                    ?.collectLatest { state ->
                        updateUi(state)
                    }
            }
        }

        // Restore a maneuver confirmation that was armed when the sheet was
        // destroyed (rotation / process recreation). The execute action is
        // re-derived through the helper from the saved identity; the saved
        // target heading is the user-adjusted one that was on screen.
        savedInstanceState?.getString(KEY_PENDING_MANEUVER)?.let { raw ->
            val pending = PilotPendingManeuver.decode(raw)
            if (pending != null) {
                val state = NauticalPlugin.engine?.getCurrentState()
                if (pending.isPrimary) {
                    maneuverHelper?.handlePrimaryManeuver(
                        settings.NAUTICAL_VESSEL_TYPE.get(),
                        state,
                        isPort = pending.isPort,
                        overrideTarget = pending.targetHeading
                    )
                } else {
                    val kind = pending.kind
                    if (kind != null) {
                        maneuverHelper?.handleSecondaryManeuver(
                            kind,
                            state,
                            overrideTarget = pending.targetHeading
                        )
                    }
                }
            }
        }

        items.add(BaseBottomSheetItem.Builder().setCustomView(customView).create())
    }

    private fun addRequirementsView() {
        addTitleItem(getString(R.string.nautical_pilot_title))
        val themedCtx = net.osmand.plus.utils.UiUtilities.getThemedContext(requireContext(), nightMode)
        val density = resources.displayMetrics.density
        val root = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val explanation = TextView(themedCtx).apply {
            setText(R.string.nautical_pilot_unavailable)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(net.osmand.plus.utils.AndroidUtils.getColorFromAttr(themedCtx, android.R.attr.textColorPrimary))
        }
        root.addView(explanation)
        val openWizardBtn = MaterialButton(themedCtx).apply {
            setText(R.string.nautical_pilot_open_setup)
            val margin = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = margin }
            setOnClickListener {
                net.osmand.plus.plugins.nautical.ui.NauticalSetupWizardDialog.show(parentFragmentManager)
                dismiss()
            }
        }
        root.addView(openWizardBtn)
        items.add(BaseBottomSheetItem.Builder().setCustomView(root).create())
    }

    private fun syncUiWithState() {
        val state = NauticalPlugin.engine?.getCurrentState()
        if (state != null) {
            updateUi(state)
        }
    }

    private fun updateLockButton() {
        if (isCourseLocked) {
            lockBtn.setIconResource(R.drawable.ic_action_lock)
            val activeColor = net.osmand.plus.utils.AndroidUtils.getColorFromAttr(requireContext(), R.attr.active_color_primary)
            lockBtn.backgroundTintList = ColorStateList.valueOf(activeColor)
            lockBtn.iconTint = ColorStateList.valueOf(Color.WHITE)
            lockBtn.contentDescription = getString(R.string.nautical_touch_lock_active)
        } else {
            lockBtn.setIconResource(R.drawable.ic_action_lock_open)
            lockBtn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            val defaultIconColor = net.osmand.plus.utils.AndroidUtils.getColorFromAttr(requireContext(), R.attr.icon_color_primary)
            lockBtn.iconTint = ColorStateList.valueOf(defaultIconColor)
            lockBtn.contentDescription = getString(R.string.nautical_lock_course)
        }
        arcView.alpha = if (isCourseLocked) 0.5f else 1.0f
        minus10Btn.isEnabled = !isCourseLocked
        minus1Btn.isEnabled = !isCourseLocked
        plus1Btn.isEnabled = !isCourseLocked
        plus10Btn.isEnabled = !isCourseLocked
        minus10Btn.alpha = if (isCourseLocked) 0.4f else 1.0f
        minus1Btn.alpha = if (isCourseLocked) 0.4f else 1.0f
        plus1Btn.alpha = if (isCourseLocked) 0.4f else 1.0f
        plus10Btn.alpha = if (isCourseLocked) 0.4f else 1.0f
    }

    private fun updateManeuverButtons() {
        maneuverHelper?.updateManeuverButtons(settings.NAUTICAL_VESSEL_TYPE.get())
    }

    private fun updateEmbeddedTargetDisplay() {
        val target = pendingTargetHeading
        if (target != null) {
            txtManeuverTargetDeg.text = app.getString(R.string.nautical_pilot_target_fmt, target)
            embeddedSlideConfirm.label = app.getString(R.string.nautical_pilot_slide_to_fmt, pendingManeuverTitle.uppercase(Locale.US), target)
        } else {
            embeddedSlideConfirm.label = app.getString(R.string.nautical_pilot_slide_to, pendingManeuverTitle.uppercase(Locale.US))
        }
    }

    private fun showEmbeddedConfirmation(request: PilotManeuverRequest) {
        confirmationJob?.cancel()
        pendingRequest = request
        pendingManeuverTitle = request.title
        pendingTargetHeading = request.targetHeading

        tacticalActionsRow.visibility = View.GONE
        layoutSecondaryManeuvers.visibility = View.GONE
        layoutEmbeddedConfirmation.visibility = View.VISIBLE

        txtManeuverTitle.text = request.title
        if (request.targetHeading != null) {
            layoutManeuverTargetSetup.visibility = View.VISIBLE
            btnManeuverDegMinus.visibility = View.VISIBLE
            btnManeuverDegPlus.visibility = View.VISIBLE
            txtManeuverTargetDeg.visibility = View.VISIBLE
            updateEmbeddedTargetDisplay()
        } else {
            btnManeuverDegMinus.visibility = View.GONE
            btnManeuverDegPlus.visibility = View.GONE
            txtManeuverTargetDeg.visibility = View.GONE
            updateEmbeddedTargetDisplay()
        }

        embeddedSlideConfirm.reset()
        embeddedSlideConfirm.onConfirm = {
            pendingRequest?.execute?.invoke(pendingTargetHeading)
            hideEmbeddedConfirmation()
        }

        confirmationJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(15000L)
            hideEmbeddedConfirmation()
        }
    }

    private fun hideEmbeddedConfirmation() {
        confirmationJob?.cancel()
        confirmationJob = null
        pendingRequest = null
        pendingTargetHeading = null
        layoutEmbeddedConfirmation.visibility = View.GONE
        tacticalActionsRow.visibility = View.VISIBLE
        embeddedSlideConfirm.reset()
    }


    private fun updateUi(state: MarineState) {
        if (!isAdded) return

        val rawMode = state.autopilotState.uppercase(Locale.US)
        val arbitrator = app.let { net.osmand.plus.plugins.nautical.engine.NauticalHelmArbitrator.getInstance(it) }
        val isLocked = arbitrator.isLockedByEmergency()

        arcView.currentMode = rawMode
        arcView.setNightMode(nightMode)
        errorLinear.setNightMode(nightMode)
        rudderView.setNightMode(nightMode)

        // Mode badge update with OsmAnd styling (localized mode word;
        // unknown engine values fall back to the raw text honestly)
        badgePilotMode.text = when (rawMode) {
            "AUTO", "COMPASS" -> getString(R.string.nautical_mode_auto_short)
            "WIND", "TWA", "AWA" -> getString(R.string.nautical_mode_wind_short)
            "TRACK", "ROUTE" -> getString(R.string.nautical_mode_track_short)
            "STANDBY", "OFF" -> getString(R.string.nautical_mode_standby)
            else -> rawMode
        }
        badgePilotMode.setBackgroundResource(R.drawable.btn_active_light)
        badgePilotMode.backgroundTintList = ContextCompat.getColorStateList(requireContext(), R.color.icon_color_osmand_light)
        badgePilotMode.setTextColor(Color.WHITE)

        // Enable/Disable mode toggle group
        if (isLocked) {
            modeToggleGroup.isEnabled = false
            modeToggleGroup.alpha = 0.5f
            arcView.isEnabled = false
            arcView.alpha = 0.5f
        } else {
            modeToggleGroup.isEnabled = true
            modeToggleGroup.alpha = 1.0f
            arcView.isEnabled = !isCourseLocked
            arcView.alpha = if (isCourseLocked) 0.5f else 1.0f
        }

        // Toggle Group Checked State
        val targetCheckedId = when (rawMode) {
            "AUTO" -> R.id.btn_mode_compass
            "WIND", "TWA", "AWA" -> R.id.btn_mode_wind
            "TRACK", "ROUTE" -> R.id.btn_mode_route
            "STANDBY" -> R.id.btn_mode_stop
            else -> View.NO_ID
        }

        if (modeToggleGroup.checkedButtonId != targetCheckedId) {
            modeToggleGroup.check(targetCheckedId)
        }

        val orangeColor = ContextCompat.getColor(requireContext(), R.color.icon_color_osmand_light)
        val defaultIconColor = net.osmand.plus.utils.AndroidUtils.getColorFromAttr(requireContext(), R.attr.icon_color_primary)
        val defaultStrokeColor = net.osmand.plus.utils.AndroidUtils.getColorFromAttr(requireContext(), R.attr.active_color_primary)

        for (btn in modeButtons) {
            val isChecked = btn.id == targetCheckedId
            if (isChecked) {
                btn.backgroundTintList = ColorStateList.valueOf(orangeColor)
                btn.iconTint = ColorStateList.valueOf(Color.WHITE)
            } else {
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                btn.iconTint = ColorStateList.valueOf(defaultIconColor)
            }
            btn.strokeColor = ColorStateList.valueOf(defaultStrokeColor)
        }

        // Headings & Deviations (null = no live data; nothing fabricated)
        val actualH = state.headingTrue?.let { Math.toDegrees(it) }
        val targetH = (state.pendingTargetHeading ?: state.targetHeading ?: state.headingTrue)?.let { Math.toDegrees(it) }
        val hdgErr: Float? = if (actualH != null && targetH != null) {
            var e = (actualH - targetH).toFloat()
            while (e > 180) e -= 360
            while (e < -180) e += 360
            e
        } else null

        if (rawMode == "WIND") {
            val awaDeg = state.windDirectionApparent?.let { Math.toDegrees(it).toInt() }
            val targetAwaDeg = state.targetWindAngleApparent?.let { Math.toDegrees(it).toInt() }
            val windErr: Float? = if (awaDeg != null && targetAwaDeg != null) {
                var e = (awaDeg - targetAwaDeg).toFloat()
                while (e > 180) e -= 360
                while (e < -180) e += 360
                e
            } else null
            errorLinear.headingError = windErr
        } else if (rawMode == "TWA") {
            val twaDeg = state.trueWindAngle?.let { Math.toDegrees(it).toInt() }
            val targetTwaDeg = state.targetWindAngleTrue?.let { Math.toDegrees(it).toInt() }
            val windErr: Float? = if (twaDeg != null && targetTwaDeg != null) {
                var e = (twaDeg - targetTwaDeg).toFloat()
                while (e > 180) e -= 360
                while (e < -180) e += 360
                e
            } else null
            errorLinear.headingError = windErr
        } else {
            errorLinear.headingError = hdgErr
        }

        if (targetH != null) arcView.targetHeading = targetH.toInt()
        if (actualH != null) arcView.actualHeading = actualH.toInt()
        state.windDirectionApparent?.let { arcView.windAngleApparent = Math.toDegrees(it).toInt() }
        state.targetWindAngleApparent?.let { arcView.targetWindAngleApparent = Math.toDegrees(it).toInt() }

        // Rudder
        state.rudderAngle?.let { rudderView.setRudderAngle(it) }

        // Predictive steering active indicator
        predictiveActiveImg.isVisible = NauticalPlugin.autopilot?.activeWaveBias?.let { abs(it) >= 0.3 } ?: false

        // Connection state dimming
        val isStale = state.connectionStatus != ConnectionStatus.CONNECTED
        steeringCard.alpha = if (isStale) 0.5f else 1.0f

        // Off-course alarm background
        if (state.isOffCourse) {
            errorLinear.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.nautical_status_bg_emergency))
        } else {
            errorLinear.setBackgroundColor(Color.TRANSPARENT)
        }

        updateManeuverButtons()
    }

    private fun speakMode(mode: String) {
        val app = activity?.application as? net.osmand.plus.OsmandApplication
        app?.player?.let { player ->
            val textId = when (mode.uppercase(Locale.US)) {
                "AUTO" -> R.string.nautical_mode_engaged_auto
                "WIND", "AWA", "TWA" -> R.string.nautical_mode_engaged_wind
                "TRACK" -> R.string.nautical_mode_engaged_track
                "STANDBY" -> R.string.nautical_mode_engaged_standby
                else -> return
            }
            player.playCommands(player.newCommandBuilder().attention(getString(textId)))
        }
    }

    override fun getRightBottomButtonTextId(): Int = DEFAULT_VALUE
    override fun getDismissButtonTextId(): Int = DEFAULT_VALUE
}
