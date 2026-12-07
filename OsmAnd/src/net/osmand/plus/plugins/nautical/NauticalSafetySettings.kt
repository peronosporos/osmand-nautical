package net.osmand.plus.plugins.nautical

import android.text.InputType
import androidx.preference.Preference
import net.osmand.plus.R as OsmAndR
import net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter
import net.osmand.plus.settings.preferences.EditTextPreferenceEx
import net.osmand.plus.settings.preferences.SwitchPreferenceEx
import java.util.Locale

internal class NauticalSafetySettings(private val host: NauticalSettingsFragment) {

    private val settings get() = host.osmandSettings

    private val app get() = host.hostApp

    private fun <T : Preference> findPreference(id: String): T? = host.findPreference(id)

    private fun getString(resId: Int, vararg formatArgs: Any?): String = host.getString(resId, *formatArgs)

    private fun requireContext() = host.requireContext()

    private fun Preference.setThemedIcon(resId: Int) {
        host.setThemedIconFor(this, resId)
    }

    // NOTE: the host property is deliberately NOT named `fragment`:
    // androidx Preference exposes a `fragment` (String) property that shadows
    // same-named helper members inside preference.apply {} and Preference
    // extension scopes, turning host calls into unresolved references
    // (see the U67 stage 1 CI incident).

    fun setupSafetyCategory() {
        setupDepthPreference(settings.NAUTICAL_SAFETY_MARGIN.id, OsmAndR.string.nautical_safety_margin_base, OsmAndR.drawable.ic_action_additional_option)

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_ENABLE_AUTO_DR.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_play_dark)
        }

        setupDistancePreference(settings.NAUTICAL_XTE_THRESHOLD.id, OsmAndR.string.nautical_xte_threshold_desc, OsmAndR.drawable.ic_action_anchor)
        setupDistancePreference(settings.NAUTICAL_LOOK_AHEAD_RADIUS_NM.id, OsmAndR.string.nautical_look_ahead_radius_nm, OsmAndR.drawable.ic_action_anchor)
        setupDistancePreference(settings.NAUTICAL_CORRIDOR_WIDTH.id, OsmAndR.string.nautical_corridor_width, OsmAndR.drawable.ic_action_additional_option)
        setupDistancePreference(settings.NAUTICAL_SAFETY_CORRIDOR_BUFFER.id, OsmAndR.string.nautical_safety_corridor_buffer, OsmAndR.drawable.ic_action_additional_option)

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_OFF_COURSE_ALARM.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_alert)
            summary = "${settings.NAUTICAL_OFF_COURSE_ALARM.get()}°"
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_ACTUATOR_ALARM_THRESHOLD.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_alert)
            summary = "${settings.NAUTICAL_ACTUATOR_ALARM_THRESHOLD.get()}%"
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_MOB_AUDIO_GUIDANCE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_volume_up)
            val available = NauticalPlugin.getInstance()?.isAudioHardwareAvailable() == true
            isEnabled = available
            isChecked = settings.NAUTICAL_MOB_AUDIO_GUIDANCE.get() && available
        }

        findPreference<Preference>("nautical_test_alarm")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_volume_up)
            setOnPreferenceClickListener {
                net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app).dispatchAlarm(net.osmand.plus.plugins.nautical.audio.AlarmType.MAP_HAZARD, loop = false)
                true
            }
        }

        findPreference<Preference>("nautical_test_tts")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_volume_up)
            setOnPreferenceClickListener {
                net.osmand.plus.plugins.nautical.audio.NauticalAudioArbiter.getInstance(app).dispatchTts(getString(OsmAndR.string.nautical_test_tts_msg))
                true
            }
        }

        findPreference<Preference>("nautical_compass_wizard")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_compass)
            setOnPreferenceClickListener {
                net.osmand.plus.views.mapwidgets.widgets.NauticalCompassWizardDialog.show(host)
                true
            }
        }
    }

    fun setupManeuverCategory() {
        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_LOCK_TOUCH_DURING_MANEUVERS.id)?.apply {
            isChecked = settings.NAUTICAL_LOCK_TOUCH_DURING_MANEUVERS.get()
            setOnPreferenceChangeListener { _, newValue ->
                settings.NAUTICAL_LOCK_TOUCH_DURING_MANEUVERS.set((newValue as? Boolean) ?: false)
                true
            }
        }
        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_MED_MOORING_VESSEL_LENGTH.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_length)
            summary = "${settings.NAUTICAL_MED_MOORING_VESSEL_LENGTH.get()} m"
        }
        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_MED_MOORING_SCOPE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            summary = "${settings.NAUTICAL_MED_MOORING_SCOPE.get()}:1"
        }
        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_TACKING_WIND_LIMIT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_wind)
            summary = getString(OsmAndR.string.nautical_fmt_value_kn, settings.NAUTICAL_TACKING_WIND_LIMIT.get())
        }
        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_MOB_AUDIO_INTERVAL.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_volume_up)
            summary = "${settings.NAUTICAL_MOB_AUDIO_INTERVAL.get()} s"
        }
        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_ARRIVAL_RADIUS.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_anchor)
            val meters = settings.NAUTICAL_ARRIVAL_RADIUS.get().toDouble()
            val (v, u) = SignalKUnitConverter.formatValue(requireContext(), settings, meters, "distance")
            val baseTitle = getString(OsmAndR.string.nautical_arrival_radius).replace(" (NM)", "")
            title = "$baseTitle ($u)"
            summary = "$v $u"
            text = v
            setOnPreferenceChangeListener { _, newValue ->
                val str = newValue?.toString()?.replace(" ", "")?.replace("\\u00A0", "") ?: ""
                try {
                    str.toDouble()
                    true
                } catch (_: NumberFormatException) {
                    false
                }
            }
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        }
    }

    fun setupAnchorAdvancedCategory() {
        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_ANCHOR_LOCKED_LOCALLY.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_lock)
        }

        setupDepthPreference(settings.NAUTICAL_ANCHOR_DEPTH.id, OsmAndR.string.nautical_anchor_label_depth, OsmAndR.drawable.ic_action_anchor)
        setupDepthPreference(settings.NAUTICAL_ANCHOR_TIDE_RISE.id, OsmAndR.string.nautical_anchor_label_tide, OsmAndR.drawable.ic_action_additional_option)
        setupDepthPreference(settings.NAUTICAL_ANCHOR_FREEBOARD.id, OsmAndR.string.nautical_anchor_label_freeboard, OsmAndR.drawable.ic_action_altitude)
        setupDepthPreference(settings.NAUTICAL_ANCHOR_BOW_OFFSET.id, OsmAndR.string.nautical_anchor_label_bow_offset, OsmAndR.drawable.ic_action_additional_option)
        setupDepthPreference(settings.NAUTICAL_ANCHOR_SAFETY_MARGIN.id, OsmAndR.string.nautical_anchor_label_safety_margin, OsmAndR.drawable.ic_action_additional_option)

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_ANCHOR_SCOPE_RATIO.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            summary = "${settings.NAUTICAL_ANCHOR_SCOPE_RATIO.get()}:1"
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_ANCHOR_ACCURACY_THRESHOLD.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            summary = "${settings.NAUTICAL_ANCHOR_ACCURACY_THRESHOLD.get()} m"
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        }

        findPreference<Preference>("nautical_clear_anchor")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_delete_dark)
            setOnPreferenceClickListener {
                settings.NAUTICAL_ANCHOR_LAT.set(0.0)
                settings.NAUTICAL_ANCHOR_LON.set(0.0)
                NauticalPlugin.getInstance()?.anchorWatchdog?.stop()
                app.showToastMessage(OsmAndR.string.nautical_anchor_cleared)
                true
            }
        }
    }

    fun setupDepthPreference(id: String, titleId: Int, iconId: Int) {
        val safetyManager = NauticalPlugin.getInstance()?.safetyManager
        findPreference<EditTextPreferenceEx>(id)?.apply {
            setThemedIcon(iconId)
            
            val meters = when (id) {
                settings.NAUTICAL_VESSEL_DRAFT.id -> settings.NAUTICAL_VESSEL_DRAFT.get().toDouble()
                settings.NAUTICAL_AIR_DRAFT.id -> settings.NAUTICAL_AIR_DRAFT.get().toDouble()
                settings.NAUTICAL_KEEL_OFFSET.id -> settings.NAUTICAL_KEEL_OFFSET.get().toDouble()
                settings.NAUTICAL_SAFETY_MARGIN.id -> settings.NAUTICAL_SAFETY_MARGIN.get().toDouble()
                settings.NAUTICAL_ANCHOR_DEPTH.id -> settings.NAUTICAL_ANCHOR_DEPTH.get().toDouble()
                settings.NAUTICAL_ANCHOR_TIDE_RISE.id -> settings.NAUTICAL_ANCHOR_TIDE_RISE.get().toDouble()
                settings.NAUTICAL_ANCHOR_BOW_OFFSET.id -> settings.NAUTICAL_ANCHOR_BOW_OFFSET.get().toDouble()
                settings.NAUTICAL_ANCHOR_FREEBOARD.id -> settings.NAUTICAL_ANCHOR_FREEBOARD.get().toDouble()
                settings.NAUTICAL_ANCHOR_SAFETY_MARGIN.id -> settings.NAUTICAL_ANCHOR_SAFETY_MARGIN.get().toDouble()
                settings.NAUTICAL_WAVE_NUDGE_THRESHOLD.id -> settings.NAUTICAL_WAVE_NUDGE_THRESHOLD.get().toDouble()
                else -> 0.0
            }
            val (v, u) = SignalKUnitConverter.formatValue(requireContext(), settings, meters, "depth")
            title = "${getString(titleId)} ($u)"
            dialogTitle = title
            summary = "$v $u"
            
            val multiplier = safetyManager?.getDepthSItoUserMultiplier() ?: 1.0
            text = String.format(Locale.US, "%.2f", meters * multiplier)

            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            }
        }
    }

    fun setupDistancePreference(id: String, titleId: Int, iconId: Int) {
        findPreference<EditTextPreferenceEx>(id)?.apply {
            setThemedIcon(iconId)
            val nm = when (id) {
                settings.NAUTICAL_XTE_THRESHOLD.id -> settings.NAUTICAL_XTE_THRESHOLD.get().toDouble()
                settings.NAUTICAL_LOOK_AHEAD_RADIUS_NM.id -> settings.NAUTICAL_LOOK_AHEAD_RADIUS_NM.get().toDouble()
                settings.NAUTICAL_CORRIDOR_WIDTH.id -> settings.NAUTICAL_CORRIDOR_WIDTH.get().toDouble()
                settings.NAUTICAL_SAFETY_CORRIDOR_BUFFER.id -> settings.NAUTICAL_SAFETY_CORRIDOR_BUFFER.get().toDouble()
                else -> 0.0
            }
            val meters = nm * 1852.0
            val (v, u) = SignalKUnitConverter.formatValue(requireContext(), settings, meters, "distance")
            val baseTitle = getString(titleId).replace(" (NM)", "")
            title = "$baseTitle ($u)"
            summary = "$v $u"
            text = v
            setOnPreferenceChangeListener { _, newValue ->
                val str = newValue?.toString()?.replace(" ", "")?.replace("\u00A0", "") ?: ""
                try {
                    str.toDouble()
                    true
                } catch (_: NumberFormatException) {
                    false
                }
            }
            setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        }
    }
}
