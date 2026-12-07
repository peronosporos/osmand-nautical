package net.osmand.plus.plugins.nautical

import android.text.InputType
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R as OsmAndR
import net.osmand.plus.settings.enums.NauticalDisplayMode
import net.osmand.plus.settings.enums.VesselContext
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.plus.settings.preferences.EditTextPreferenceEx
import net.osmand.plus.settings.preferences.ListPreferenceEx
import net.osmand.plus.settings.preferences.SwitchPreferenceEx

/**
 * Display, vessel-context, modules, maintenance, vessel and autopilot-tuning
 * category preference setup, extracted verbatim from NauticalSettingsFragment
 * (god-class decomposition stage 5). Fragment members are reached through the
 * small delegation surface below; behavior is unchanged.
 */
internal class NauticalVesselSettings(private val host: NauticalSettingsFragment) {

    private val settings get() = host.osmandSettings

    private val app get() = host.hostApp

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

    fun setupDisplayCategory() {
        findPreference<ListPreferenceEx>(settings.NAUTICAL_DISPLAY_MODE.id)?.apply {
            entries = arrayOf(
                getString(OsmAndR.string.nautical_display_mode_normal),
                getString(OsmAndR.string.nautical_display_mode_dark),
                getString(OsmAndR.string.nautical_display_mode_sunlight),
            )
            entryValues = arrayOf(
                NauticalDisplayMode.NORMAL.name,
                NauticalDisplayMode.DARK.name,
                NauticalDisplayMode.SUNLIGHT.name,
            )
            val currentMode = settings.NAUTICAL_DISPLAY_MODE.get()
            value = currentMode.name
            summary = when (currentMode) {
                NauticalDisplayMode.DARK -> getString(OsmAndR.string.nautical_display_mode_dark)
                NauticalDisplayMode.SUNLIGHT -> getString(OsmAndR.string.nautical_display_mode_sunlight)
                else -> getString(OsmAndR.string.nautical_display_mode_normal)
            }
            setThemedIcon(OsmAndR.drawable.ic_action_appearance)
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_HEAVY_WEATHER_MODE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_alert)
        }
    }

    fun setupVesselContext() {
        findPreference<ListPreferenceEx>(settings.NAUTICAL_VESSEL_CONTEXT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
            entries = VesselContext.entries.map { getString(it.titleId) }.toTypedArray()
            entryValues = VesselContext.entries.map { it.name }.toTypedArray()
            val current = settings.NAUTICAL_VESSEL_CONTEXT.get()
            value = current.name
            summary = getString(current.titleId)
        }
    }

    fun setupModulesCategory() {
        val modules = listOf(
            settings.NAUTICAL_AIS_ENABLED,
            settings.NAUTICAL_RADAR_ENABLED,
            settings.NAUTICAL_DEPTH_PROFILE_ENABLED,
            settings.NAUTICAL_POLAR_OVERLAY_ENABLED,
            settings.NAUTICAL_COCKPIT_MODE_STRIP_ENABLED,
            settings.NAUTICAL_MODULE_TIDES,
            settings.NAUTICAL_MODULE_GRIB,
            settings.NAUTICAL_VHF_ENABLED,
            settings.NAUTICAL_MODULE_LOGBOOK,
            settings.NAUTICAL_MODULE_ENC,
            settings.NAUTICAL_MODULE_RASTER,
            settings.NAUTICAL_NAVTEX_ENABLED
        )
        modules.forEach { pref ->
            findPreference<SwitchPreferenceEx>(pref.id)?.apply {
                setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            }
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_GRIB_SOURCE_SIGNALK.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
        }
    }

    fun setupMaintenanceCategory() {
        findPreference<Preference>("nautical_diagnostics")?.setThemedIcon(OsmAndR.drawable.ic_action_info)
        findPreference<Preference>("nautical_advanced_tuning")?.setThemedIcon(OsmAndR.drawable.ic_action_settings)
        findPreference<Preference>("nautical_boat_ai")?.setThemedIcon(OsmAndR.drawable.ic_action_android)
        findPreference<Preference>("nautical_checklists")?.setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
        findPreference<Preference>("nautical_notifications")?.setThemedIcon(OsmAndR.drawable.ic_action_alert)
        findPreference<Preference>("nautical_safety_regions")?.setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
        findPreference<Preference>("nautical_replay_manager")?.setThemedIcon(OsmAndR.drawable.ic_action_play_dark)
        findPreference<Preference>("nautical_hardware_health")?.setThemedIcon(OsmAndR.drawable.ic_action_info)
        findPreference<Preference>("nautical_clear_data")?.setThemedIcon(OsmAndR.drawable.ic_action_delete_dark)

        findPreference<Preference>("nautical_enc_manager")?.apply {
            NauticalPlugin.getInstance()?.s57SpatialIndex?.let { index ->
                host.lifecycleScope.launch {
                    index.indexingStatus.collectLatest { status ->
                        summary = status.localized(app)
                    }
                }
            }
        }

        findPreference<Preference>("nautical_tide_manager")?.apply {
            host.lifecycleScope.launch {
                NauticalPlugin.engine?.marineStateFlow?.collectLatest { state ->
                    summary = state.tide?.stationName ?: getString(OsmAndR.string.shared_string_none)
                }
            }
        }
    }

    fun setupVesselCategory() {
        val vesselTypePref = findPreference<ListPreferenceEx>(settings.NAUTICAL_VESSEL_TYPE.id)
        val shuntingPref = findPreference<SwitchPreferenceEx>(settings.NAUTICAL_MULTIHULL_SHUNTING.id)

        vesselTypePref?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
            entries = arrayOf(
                getString(OsmAndR.string.nautical_vessel_type_conventional_entry),
                getString(OsmAndR.string.nautical_vessel_type_proa_entry)
            )
            entryValues = arrayOf("CONVENTIONAL", "PROA")
            val type = settings.NAUTICAL_VESSEL_TYPE.get()
            value = type.name
            summary = when (type) {
                net.osmand.plus.settings.enums.VesselType.PROA -> getString(OsmAndR.string.nautical_vessel_type_summary_proa)
                else -> getString(OsmAndR.string.nautical_vessel_type_summary_conventional)
            }
        }

        shuntingPref?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_refresh_dark)
            val isProa = settings.NAUTICAL_VESSEL_TYPE.get() == net.osmand.plus.settings.enums.VesselType.PROA
            if (isProa) {
                settings.NAUTICAL_MULTIHULL_SHUNTING.set(true)
            }
            isChecked = settings.NAUTICAL_MULTIHULL_SHUNTING.get()
            summary = getString(OsmAndR.string.nautical_multihull_shunting_desc)
        }

        host.safetySettings.setupDepthPreference(settings.NAUTICAL_VESSEL_DRAFT.id, OsmAndR.string.nautical_vessel_draft_base, OsmAndR.drawable.ic_action_sail_boat_dark)
        host.safetySettings.setupDepthPreference(settings.NAUTICAL_AIR_DRAFT.id, OsmAndR.string.nautical_vessel_air_draft_label, OsmAndR.drawable.ic_action_altitude)
        host.safetySettings.setupDepthPreference(settings.NAUTICAL_KEEL_OFFSET.id, OsmAndR.string.nautical_keel_offset_title, OsmAndR.drawable.ic_action_additional_option)

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_WIND_ALIGNMENT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_wind)
            summary = "${settings.NAUTICAL_WIND_ALIGNMENT.get()}°"
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_HEADING_REFERENCE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_compass)
            entries = arrayOf(getString(OsmAndR.string.nautical_heading_reference_true), getString(OsmAndR.string.nautical_heading_reference_mag))
            entryValues = arrayOf("TRUE", "MAGNETIC")
            val ref = settings.NAUTICAL_HEADING_REFERENCE.get()
            value = ref.name
            summary = if (ref == net.osmand.plus.settings.enums.HeadingReference.TRUE) getString(OsmAndR.string.nautical_heading_reference_true) else getString(OsmAndR.string.nautical_heading_reference_mag)
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_TTW_MODE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            entries = arrayOf(getString(OsmAndR.string.nautical_ttw_mode_sog), getString(OsmAndR.string.nautical_ttw_mode_vmg))
            entryValues = arrayOf("SOG", "VMG")
            val mode = settings.NAUTICAL_TTW_MODE.get()
            value = mode.name
            summary = if (mode == net.osmand.plus.settings.enums.TtwMode.SOG) getString(OsmAndR.string.nautical_ttw_mode_sog) else getString(OsmAndR.string.nautical_ttw_mode_vmg)
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_ACTIVE_SAIL_PLAN.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
            summary = settings.NAUTICAL_ACTIVE_SAIL_PLAN.get().ifEmpty { getString(OsmAndR.string.shared_string_none) }
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.SAIL_INVENTORY)
                true
            }
        }
    }

    fun setupAutopilotTuningCategory() {
        findPreference<ListPreferenceEx>(settings.NAUTICAL_PILOT_SEA_STATE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            // Douglas sea state scale 0-9; bare digits carried no meaning for
            // the user, entries now show the localized WMO scale names.
            val options = (0..9).map { it.toString() }.toTypedArray()
            entries = options.map { host.seaStateLabel(it.toInt()) }.toTypedArray()
            entryValues = options
            val current = settings.NAUTICAL_PILOT_SEA_STATE.get() ?: 3
            value = current.toString()
            summary = host.seaStateLabel(current)
        }

        val tuningPrefs = listOf(
            settings.NAUTICAL_RUDDER_GAIN,
            settings.NAUTICAL_COUNTER_RUDDER,
            settings.NAUTICAL_AUTO_TRIM,
            settings.NAUTICAL_FILTER_SENSITIVITY,
            settings.NAUTICAL_RUDDER_LIMIT
        )
        tuningPrefs.forEach { pref ->
            findPreference<EditTextPreferenceEx>(pref.id)?.apply {
                setThemedIcon(OsmAndR.drawable.ic_action_settings)
                summary = pref.get().toString()
                setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
            }
        }
    }
}
