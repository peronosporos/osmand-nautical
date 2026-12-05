package net.osmand.plus.plugins.nautical

import android.content.Context
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import net.osmand.plus.R as OsmAndR

/**
 * Screens-category setup plus module-details and secure-connection
 * visibility updates, extracted verbatim from NauticalSettingsFragment
 * (god-class decomposition stage 6). Fragment members are reached through
 * the small delegation surface below; behavior is unchanged.
 */
internal class NauticalScreensSettings(private val host: NauticalSettingsFragment) {

    private val settings get() = host.osmandSettings

    private val app get() = host.hostApp

    private fun <T : Preference> findPreference(id: String): T? = host.findPreference(id)

    private fun requireContext(): Context = host.requireContext()

    private fun Preference.setThemedIcon(resId: Int) {
        host.setThemedIconFor(this, resId)
    }

    // NOTE: the host property is deliberately NOT named `fragment`:
    // androidx Preference exposes a `fragment` (String) property that shadows
    // same-named helper members inside preference.apply {} and Preference
    // extension scopes, turning host calls into unresolved references
    // (see the U67 stage 1 CI incident).

    fun updateModuleDetailsVisibility() {
        val caps = NauticalPlugin.engine?.capabilityManager?.capabilities?.value
        val isWatch = WearOsNauticalManager(requireContext()).isWatchMode()
        
        findPreference<PreferenceCategory>("ais_details_group")?.isVisible = settings.NAUTICAL_AIS_ENABLED.get() && !isWatch
        findPreference<PreferenceCategory>("vhf_details_group")?.isVisible = settings.NAUTICAL_VHF_ENABLED.get() && !isWatch
        findPreference<PreferenceCategory>("navtex_details_group")?.isVisible = settings.NAUTICAL_NAVTEX_ENABLED.get() && !isWatch
        findPreference<PreferenceCategory>("logbook_details_group")?.isVisible = settings.NAUTICAL_MODULE_LOGBOOK.get() && !isWatch
        findPreference<PreferenceCategory>("grib_details_group")?.isVisible = settings.NAUTICAL_MODULE_GRIB.get() && !isWatch
        
        findPreference<PreferenceCategory>("nautical_autopilot_tuning_category")?.isVisible = caps?.hasAdvancedAutopilot == true && !isWatch
        findPreference<PreferenceCategory>("nautical_energy_category")?.isVisible = caps?.hasEnergyManagement == true && !isWatch
        
        val hasSmart = (caps?.hasNavtex == true || caps?.hasAiBridge == true) && !isWatch
        findPreference<PreferenceCategory>("nautical_smart_category")?.isVisible = hasSmart
        findPreference<Preference>("nautical_boat_ai")?.isVisible = caps?.hasAiBridge == true && !isWatch
        findPreference<Preference>("nautical_notifications")?.isVisible = true
        findPreference<Preference>("nautical_safety_regions")?.isVisible = !isWatch
        findPreference<Preference>("nautical_checklists")?.isVisible = caps?.hasChecklists == true && !isWatch
        
        // Maneuver section logic - hide if not in BOAT mode (safety)
        val isBoat = app.settings.APPLICATION_MODE.get().isDerivedRoutingFrom(net.osmand.plus.settings.backend.ApplicationMode.BOAT)
        findPreference<PreferenceCategory>("nautical_maneuver_category")?.isVisible = isBoat && !isWatch
        
        // Hide advanced maintenance on watch
        findPreference<Preference>("nautical_advanced_tuning")?.isVisible = !isWatch
        findPreference<Preference>("nautical_diagnostics")?.isVisible = !isWatch
        findPreference<Preference>("nautical_discovery_mdns")?.isVisible = !isWatch
    }

    fun updateSecureSettingsVisibility(useSecure: Boolean) {
        findPreference<Preference>(settings.NAUTICAL_SERVER_USERNAME.id)?.isVisible = useSecure
        findPreference<Preference>(settings.NAUTICAL_SERVER_PASSWORD.id)?.isVisible = useSecure
        findPreference<Preference>(settings.NAUTICAL_SIGNAL_K_AUTH_TOKEN.id)?.isVisible = useSecure
        findPreference<Preference>(settings.NAUTICAL_TRUST_ALL_CERTIFICATES.id)?.isVisible = useSecure
    }

    fun setupScreensCategory() {
        findPreference<Preference>("nautical_screen_vessel")?.setThemedIcon(OsmAndR.drawable.ic_action_sail_boat_dark)
        findPreference<Preference>("nautical_screen_safety")?.setThemedIcon(OsmAndR.drawable.ic_action_alert)
        findPreference<Preference>("nautical_screen_targets")?.setThemedIcon(OsmAndR.drawable.ic_action_group_list)
        findPreference<Preference>("nautical_screen_connection")?.setThemedIcon(OsmAndR.drawable.ic_action_antenna)
        findPreference<Preference>("nautical_screen_charts")?.setThemedIcon(OsmAndR.drawable.ic_action_world_globe)
        findPreference<Preference>("nautical_master_telemetry")?.setThemedIcon(OsmAndR.drawable.ic_sensors_search)
    }
}
