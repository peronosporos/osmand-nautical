package net.osmand.plus.plugins.nautical

import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import net.osmand.plus.R as OsmAndR
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.plus.settings.preferences.EditTextPreferenceEx
import net.osmand.plus.settings.preferences.ListPreferenceEx
import net.osmand.plus.settings.preferences.SwitchPreferenceEx

/**
 * VHF, NAVTEX, logbook, chart-overlay, NMEA-diagnostics and cockpit-ergonomics
 * category preference setup, extracted verbatim from NauticalSettingsFragment
 * (god-class decomposition stage 4). Fragment members are reached through the
 * small delegation surface below; behavior is unchanged.
 */
internal class NauticalCommsSettings(private val host: NauticalSettingsFragment) {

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

    fun setupVhfCategory() {
        findPreference<Preference>("nautical_vhf_history_view")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_group_list)
            setOnPreferenceClickListener {
                val url = settings.NAUTICAL_VHF_BACKEND_URL.get()
                if (url.isEmpty()) {
                    app.showToastMessage(OsmAndR.string.nautical_vhf_url_missing)
                } else {
                    net.osmand.plus.plugins.nautical.ui.VhfHistoryBottomSheet.show(host.parentFragmentManager)
                }
                true
            }
        }

        findPreference<Preference>("nautical_switch_panel")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.NAUTICAL_SWITCH_PANEL)
                true
            }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_VHF_BACKEND_URL.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_antenna)
            summary = settings.NAUTICAL_VHF_BACKEND_URL.get().ifEmpty { getString(OsmAndR.string.shared_string_none) }
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_VHF_AUTO_REPLAY.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_play_dark)
            isChecked = settings.NAUTICAL_VHF_AUTO_REPLAY.get()
        }

        // E78 (zph/signalk-vhf-watch interop): the recording-backend type
        // picker. The value persists through the custom-render-property
        // channel (a registered preference would need the read-only
        // OsmandSettings), so the row is code-built like the GRIB sheet's
        // programmatic toggles: tapping it opens a single-choice dialog
        // bound to NauticalVhfManager.VHF_BACKEND_TYPE_PROP. The SAME
        // backend URL setting carries either the vendor backend root or
        // the Signal K server base URL, per the type.
        findPreference<PreferenceCategory>("vhf_details_group")?.apply {
            val labels = arrayOf(
                getString(OsmAndR.string.nautical_vhf_backend_type_vendor),
                getString(OsmAndR.string.nautical_vhf_backend_type_vhfwatch)
            )
            val values = arrayOf(
                net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_VENDOR,
                net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_VHFWATCH
            )
            fun currentType(): String =
                settings.getCustomRenderProperty(
                    net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_PROP,
                    net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_VENDOR
                ).get()
            fun labelFor(value: String): String =
                if (value == net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_VHFWATCH) labels[1] else labels[0]
            val typePref = Preference(host.requireContext())
            typePref.layoutResource = OsmAndR.layout.preference_with_descr
            typePref.title = getString(OsmAndR.string.nautical_vhf_backend_type_title)
            typePref.summary = labelFor(currentType())
            // NOTE: the class's setThemedIcon extension would target the
            // CATEGORY inside this apply scope, so the fragment helper is
            // called explicitly for the row itself.
            host.setThemedIconFor(typePref, OsmAndR.drawable.ic_action_settings)
            typePref.setOnPreferenceClickListener {
                MaterialAlertDialogBuilder(host.requireContext())
                    .setTitle(getString(OsmAndR.string.nautical_vhf_backend_type_title))
                    .setSingleChoiceItems(labels, if (currentType() == net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_VHFWATCH) 1 else 0) { dialog, which ->
                        settings.getCustomRenderProperty(
                            net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_PROP,
                            net.osmand.plus.plugins.nautical.network.NauticalVhfManager.VHF_BACKEND_TYPE_VENDOR
                        ).set(values[which])
                        typePref.summary = labels[which]
                        dialog.dismiss()
                    }
                    .setNegativeButton(OsmAndR.string.shared_string_cancel, null)
                    .show()
                true
            }
            addPreference(typePref)
        }
    }

    fun setupNavtexCategory() {
        findPreference<SwitchPreferenceEx>(settings.NAVTEX_ONLY_URGENT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_alert)
            isChecked = settings.NAVTEX_ONLY_URGENT.get()
        }

        findPreference<EditTextPreferenceEx>(settings.NAVTEX_SUBJECT_FILTER.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_filter)
            summary = settings.NAVTEX_SUBJECT_FILTER.get().ifEmpty { getString(OsmAndR.string.shared_string_none) }
        }

        findPreference<EditTextPreferenceEx>(settings.NAVTEX_MAX_DISTANCE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_anchor)
            val dist = settings.NAVTEX_MAX_DISTANCE.get()
            summary = if (dist > 0) "$dist km" else getString(OsmAndR.string.shared_string_none)
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_NAVTEX_EXPIRY_HOURS.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            summary = "${settings.NAUTICAL_NAVTEX_EXPIRY_HOURS.get()} h"
        }
    }

    fun setupLogbookCategory() {
        findPreference<Preference>("nautical_open_logbook")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_note_dark)
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.MARINE_LOGBOOK)
                true
            }
        }

        findPreference<Preference>("nautical_passage_plan")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_track_16)
            setOnPreferenceClickListener {
                BaseSettingsFragment.showInstance(host.requireActivity(), SettingsScreenType.NAUTICAL_PASSAGE_PLAN)
                true
            }
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_LOGBOOK_INTERVAL.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            val values = arrayOf(0, 15, 30, 60, 120, 240, 360, 1440)
            entries = values.map { if (it == 0) getString(OsmAndR.string.nautical_log_interval_immediate) else getString(OsmAndR.string.nautical_log_interval_min_fmt, it) }.toTypedArray()
            entryValues = values.map { it.toString() }.toTypedArray()
            val current = settings.NAUTICAL_LOGBOOK_INTERVAL.get()
            value = current.toString()
            summary = if (current == 0) getString(OsmAndR.string.nautical_log_interval_immediate) else getString(OsmAndR.string.nautical_log_interval_min_fmt, current)
        }
        
        findPreference<Preference>("nautical_module_logbook")?.apply {
             val connected = NauticalPlugin.getInstance()?.isSignalKConnected() == true
             if (!connected) {
                 summary = getString(OsmAndR.string.nautical_logbook_sync_msg)
             }
        }
    }

    fun setupChartOverlaysCategory() {
        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_SHOW_DEAD_RECKONING.id)?.apply {
            isChecked = settings.NAUTICAL_SHOW_DEAD_RECKONING.get()
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_SHOW_ISOCHRONES.id)?.apply {
            isChecked = settings.NAUTICAL_SHOW_ISOCHRONES.get()
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_SHOW_ANCHOR_ZONE.id)?.apply {
            isChecked = settings.NAUTICAL_SHOW_ANCHOR_ZONE.get()
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_SHOW_POLAR_OVERLAY.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
            isChecked = settings.NAUTICAL_SHOW_POLAR_OVERLAY.get()
        }
        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_SHOW_DEPTH_PROFILE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            isChecked = settings.NAUTICAL_SHOW_DEPTH_PROFILE.get()
        }
    }

    fun setupNmeaDiagnosticsCategory() {
        findPreference<ListPreferenceEx>(settings.NAUTICAL_SENSOR_FALLBACK_TIMEOUT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            fun secondsLabel(sec: Float, isDefault: Boolean): String = if (isDefault) {
                getString(OsmAndR.string.nautical_settings_seconds_default_fmt, sec.toString(), getString(OsmAndR.string.shared_string_default))
            } else {
                getString(OsmAndR.string.nautical_settings_seconds_fmt, sec.toString())
            }
            entries = arrayOf(secondsLabel(1.5f, false), secondsLabel(3.0f, true), secondsLabel(5.0f, false), secondsLabel(10.0f, false))
            entryValues = arrayOf("1.5", "3.0", "5.0", "10.0")
            val current = settings.NAUTICAL_SENSOR_FALLBACK_TIMEOUT.get()
            value = current.toString()
            summary = secondsLabel(current, current == 3.0f)
            setOnPreferenceChangeListener { _, newValue ->
                val f = (newValue as? String)?.toFloatOrNull() ?: 3.0f
                settings.NAUTICAL_SENSOR_FALLBACK_TIMEOUT.set(f)
                summary = secondsLabel(f, f == 3.0f)
                true
            }
        }
    }

    fun setupCockpitErgonomicsCategory() {
        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_WET_SCREEN_VOLUME_KEYS.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_lock)
            isChecked = settings.NAUTICAL_WET_SCREEN_VOLUME_KEYS.get()
        }
    }
}
