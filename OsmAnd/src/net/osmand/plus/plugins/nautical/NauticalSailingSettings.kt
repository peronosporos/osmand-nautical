package net.osmand.plus.plugins.nautical

import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R as OsmAndR
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.viewmodel.SailingPerformanceSettingsViewModel
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.plus.settings.preferences.EditTextPreferenceEx
import net.osmand.plus.settings.preferences.ListPreferenceEx
import net.osmand.plus.settings.preferences.SwitchPreferenceEx

/**
 * Sailing and AIS category preference setup, extracted verbatim from
 * NauticalSettingsFragment (god-class decomposition stage 3).
 * Fragment members are reached through the small delegation surface
 * below; behavior is unchanged.
 */
internal class NauticalSailingSettings(private val host: NauticalSettingsFragment) {

    private val settings get() = host.osmandSettings

    private fun <T : Preference> findPreference(id: String): T? = host.findPreference(id)

    private fun getString(resId: Int, vararg formatArgs: Any?): String = host.getString(resId, *formatArgs)

    private fun Preference.setThemedIcon(resId: Int) {
        host.setThemedIconFor(this, resId)
    }

    // NOTE: the host property is deliberately NOT named `fragment`:
    // androidx Preference exposes a `fragment` (String) property that shadows
    // same-named helper members inside preference.apply {} and Preference
    // extension scopes, turning host calls into unresolved references
    // (see the U67 stage 1 CI incident).

    fun setupSailingCategory() {
        findPreference<Preference>("sailing_performance")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.SAILING_PERFORMANCE_SETTINGS)
                true
            }
            
            // Integrate SailingPerformanceSettingsViewModel to show active polar
            val connected = NauticalPlugin.getInstance()?.isSignalKConnected() == true
            if (!connected) {
                summary = getString(OsmAndR.string.nautical_disconnected_performance_msg)
            } else {
                SailingDependencyContainer.performanceRepository?.let { repo ->
                    val vm = SailingPerformanceSettingsViewModel(repo)
                    host.lifecycleScope.launch {
                        vm.activePolarName.collectLatest { name ->
                            summary = name
                        }
                    }
                }
            }
        }

        findPreference<Preference>("nautical_polar_wizard")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.NAUTICAL_POLAR_WIZARD)
                true
            }
        }

        findPreference<Preference>("nautical_polar_recorder")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_rec_start)
            setOnPreferenceClickListener {
                net.osmand.plus.plugins.nautical.ui.polar.PolarRecorderBottomSheet.show(host.parentFragmentManager)
                true
            }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_LAYLINES_TACK_ANGLE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            summary = "${settings.NAUTICAL_LAYLINES_TACK_ANGLE.get()}°"
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_LEEWAY_COEFFICIENT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            summary = settings.NAUTICAL_LEEWAY_COEFFICIENT.get().toString()
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_MANUAL_LEEWAY_ANGLE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            summary = "${settings.NAUTICAL_MANUAL_LEEWAY_ANGLE.get()}°"
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_PREDICTIVE_STEERING.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_wind)
            isChecked = settings.NAUTICAL_PREDICTIVE_STEERING.get()
            
            // Item 14 & 15: Enhance summary with status warning.
            // EB1-01 (E43b): read wave presence through the repository's
            // load-time flag; under timestep paging gridData holds
            // placeholder steps whose arrays are null by design.
            val hasWaves = SailingDependencyContainer.gribRepository?.hasWaveData ?: false
            
            if (!hasWaves) {
                summary = "${getString(OsmAndR.string.nautical_predictive_steering_desc)} (${getString(OsmAndR.string.nautical_wave_data_missing)})"
            }
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_SHADOW_DRIVE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_WAVE_BIAS_SENSITIVITY.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            entries = arrayOf(getString(OsmAndR.string.nautical_wave_bias_low), getString(OsmAndR.string.nautical_wave_bias_medium), getString(OsmAndR.string.nautical_wave_bias_high))
            entryValues = arrayOf("20", "50", "80")
            val current = settings.NAUTICAL_WAVE_BIAS_SENSITIVITY.get()
            value = current.toString()
            summary = "$current%"
        }

        host.safetySettings.setupDepthPreference(settings.NAUTICAL_WAVE_NUDGE_THRESHOLD.id, OsmAndR.string.nautical_wave_nudge_threshold, OsmAndR.drawable.ic_action_additional_option)
    }

    fun setupAisCategory() {
        val plugin = NauticalPlugin.getInstance() ?: return

        findPreference<ListPreferenceEx>(plugin.aisObjLostTimeout.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            val entryValuesArr = arrayOf(3, 5, 7, 10, 12, 15, 20)
            entries = entryValuesArr.map { "$it ${getString(OsmAndR.string.shared_string_minute_lowercase)}" }.toTypedArray()
            entryValues = entryValuesArr.map { it.toString() }.toTypedArray()
            val current = plugin.aisObjLostTimeout.get()
            value = current.toString()
            summary = "$current ${getString(OsmAndR.string.shared_string_minute_lowercase)}"
        }

        findPreference<ListPreferenceEx>(plugin.aisShipLostTimeout.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            val entryValuesArr = arrayOf(2, 3, 4, 5, 7, 10, 15, 100)
            entries = entryValuesArr.mapIndexed { index, i ->
                if (index == (entryValuesArr.size - 1)) getString(OsmAndR.string.shared_string_disabled)
                else "$i ${getString(OsmAndR.string.shared_string_minute_lowercase)}"
            }.toTypedArray()
            entryValues = entryValuesArr.map { it.toString() }.toTypedArray()
            val current = plugin.aisShipLostTimeout.get()
            value = current.toString()
            summary = if (current == 100) getString(OsmAndR.string.shared_string_disabled) else "$current ${getString(OsmAndR.string.shared_string_minute_lowercase)}"
        }

        findPreference<ListPreferenceEx>(plugin.aisCpaWarningTime.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            val entryValuesArr = arrayOf(0, 1, 5, 10, 20, 30, 60)
            entries = entryValuesArr.map { if (it == 0) getString(OsmAndR.string.shared_string_disabled) else "$it ${getString(OsmAndR.string.shared_string_minute_lowercase)}" }.toTypedArray()
            entryValues = entryValuesArr.map { it.toString() }.toTypedArray()
            val current = plugin.aisCpaWarningTime.get()
            value = current.toString()
            summary = if (current == 0) getString(OsmAndR.string.shared_string_disabled) else "$current ${getString(OsmAndR.string.shared_string_minute_lowercase)}"
            findPreference<Preference>(plugin.aisCpaWarningDistance.id)?.isEnabled = current != 0
        }

        findPreference<ListPreferenceEx>(plugin.aisCpaWarningDistance.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_anchor)
            val entryValuesArr = arrayOf(0.02f, 0.05f, 0.1f, 0.2f, 0.5f, 1.0f, 2.0f)
            entries = entryValuesArr.map { getString(OsmAndR.string.nautical_fmt_value_nm, it) }.toTypedArray()
            entryValues = entryValuesArr.map { it.toString() }.toTypedArray()
            val current = plugin.aisCpaWarningDistance.get()
            value = current.toString()
            summary = getString(OsmAndR.string.nautical_fmt_value_nm, current)
        }

        findPreference<EditTextPreferenceEx>(plugin.aisOwnMmsi.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
            summary = plugin.aisOwnMmsi.get().toString()
        }

        findPreference<SwitchPreferenceEx>(plugin.aisDisplayOwnPosition.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_user)
            isChecked = plugin.aisDisplayOwnPosition.get()
            isEnabled = plugin.aisOwnMmsi.get() != 0
        }

        findPreference<Preference>("nautical_ais_buddies")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_group_list)
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.NAUTICAL_AIS_BUDDIES)
                true
            }
        }
    }
}
