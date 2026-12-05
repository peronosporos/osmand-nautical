package net.osmand.plus.plugins.nautical

import androidx.preference.Preference
import net.osmand.plus.R as OsmAndR
import net.osmand.plus.settings.preferences.EditTextPreferenceEx
import net.osmand.plus.settings.preferences.ListPreferenceEx
import net.osmand.plus.settings.preferences.SwitchPreferenceEx

/**
 * Connection-category preference setup, extracted verbatim from
 * NauticalSettingsFragment (god-class decomposition stage 1).
 * Fragment members are reached through the small delegation surface
 * below; behavior is unchanged.
 */
internal class NauticalConnectionSettings(private val fragment: NauticalSettingsFragment) {

    private val settings get() = fragment.osmandSettings

    private fun <T : Preference> findPreference(id: String): T? = fragment.findPreference(id)

    private fun getString(resId: Int): String = fragment.getString(resId)

    private fun requireContext() = fragment.requireContext()

    private fun Preference.setThemedIcon(resId: Int) {
        fragment.setThemedIconFor(this, resId)
    }

    // NOTE: inside preference.apply {} blocks the unqualified name `fragment`
    // resolves to androidx Preference.fragment (String), shadowing the helper
    // property; host references there must use the explicit
    // this@NauticalConnectionSettings.fragment receiver.

    fun setupConnectionCategory() {
        findPreference<Preference>("nautical_discovery_mdns")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_sensors_search)
            setOnPreferenceClickListener {
                this@NauticalConnectionSettings.fragment.showDiscoveryDialog()
                true
            }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_SERVER_IP.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_world_globe)
            summary = settings.NAUTICAL_SERVER_IP.get().ifEmpty { getString(OsmAndR.string.nautical_server_ip_desc) }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_SERVER_PORT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            summary = settings.NAUTICAL_SERVER_PORT.get().ifEmpty { getString(OsmAndR.string.nautical_server_port_desc) }
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_USE_SECURE_CONNECTION.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_lock)
            isChecked = settings.NAUTICAL_USE_SECURE_CONNECTION.get()
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_SERVER_USERNAME.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_user)
            summary = settings.NAUTICAL_SERVER_USERNAME.get().ifEmpty { getString(OsmAndR.string.nautical_server_username_desc) }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_SERVER_PASSWORD.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_lock)
            summary = if (settings.NAUTICAL_SERVER_PASSWORD.get().isEmpty()) {
                getString(OsmAndR.string.nautical_server_password_desc)
            } else {
                getString(OsmAndR.string.nautical_password_mask)
            }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_SIGNAL_K_AUTH_TOKEN.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_lock)
            summary = if (settings.NAUTICAL_SIGNAL_K_AUTH_TOKEN.get().isEmpty()) getString(OsmAndR.string.shared_string_none) else getString(OsmAndR.string.nautical_password_mask)
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_TRUST_ALL_CERTIFICATES.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            isChecked = settings.NAUTICAL_TRUST_ALL_CERTIFICATES.get()
        }

        findPreference<SwitchPreferenceEx>(settings.NAUTICAL_FORCE_WATCH_LAYOUT.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            isEnabled = !WearOsNauticalManager(requireContext()).isWatchMode() || settings.NAUTICAL_FORCE_WATCH_LAYOUT.get()
            if (!isEnabled) {
                summary = getString(OsmAndR.string.nautical_force_watch_layout_desc) + " (" + getString(OsmAndR.string.nautical_watch_mode_active) + ")"
            }
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_TELEMETRY_REFRESH_RATE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_time)
            entries = arrayOf(getString(OsmAndR.string.nautical_refresh_rate_1s), getString(OsmAndR.string.nautical_refresh_rate_2s), getString(OsmAndR.string.nautical_refresh_rate_5s))
            entryValues = arrayOf("1", "2", "5")
            val refreshRate = settings.NAUTICAL_TELEMETRY_REFRESH_RATE.get()
            value = refreshRate.toString()
            summary = when (refreshRate) {
                1 -> getString(OsmAndR.string.nautical_refresh_rate_1s)
                2 -> getString(OsmAndR.string.nautical_refresh_rate_2s)
                5 -> getString(OsmAndR.string.nautical_refresh_rate_5s)
                else -> getString(OsmAndR.string.nautical_refresh_rate_1s)
            }
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_NMEA_SOURCE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            entries = arrayOf(
                getString(OsmAndR.string.nautical_nmea_source_signalk),
                getString(OsmAndR.string.nautical_nmea_source_bluetooth),
                getString(OsmAndR.string.nautical_nmea_source_usb),
                getString(OsmAndR.string.nautical_nmea_source_tcp),
            )
            entryValues = arrayOf(
                net.osmand.plus.settings.enums.NmeaSource.SIGNALK.name,
                net.osmand.plus.settings.enums.NmeaSource.BLUETOOTH.name,
                net.osmand.plus.settings.enums.NmeaSource.USB.name,
                net.osmand.plus.settings.enums.NmeaSource.TCP.name
            )
            val source = settings.NAUTICAL_NMEA_SOURCE.get()
            value = source.name
            summary = getString(source.titleId)
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_BT_DEVICE_ADDRESS.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_bluetooth)
            summary = settings.NAUTICAL_BT_DEVICE_ADDRESS.get().ifEmpty { getString(OsmAndR.string.shared_string_none) }
        }

        findPreference<EditTextPreferenceEx>(settings.NAUTICAL_USB_DEVICE_NAME.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            summary = settings.NAUTICAL_USB_DEVICE_NAME.get().ifEmpty { getString(OsmAndR.string.shared_string_none) }
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_NMEA_BAUD_RATE.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_settings)
            val baudRates = arrayOf("4800", "9600", "19200", "38400", "57600", "115200")
            entries = baudRates
            entryValues = baudRates
            val current = settings.NAUTICAL_NMEA_BAUD_RATE.get().toString()
            value = current
            summary = current
        }

        findPreference<ListPreferenceEx>(settings.NAUTICAL_RECEIVE_IN_BACKGROUND.id)?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_play_dark)
            entries = arrayOf(getString(OsmAndR.string.shared_string_yes), getString(OsmAndR.string.shared_string_no))
            entryValues = arrayOf(true.toString(), false.toString())
            val isEnabled = settings.NAUTICAL_RECEIVE_IN_BACKGROUND.get()
            value = isEnabled.toString()
            summary = if (isEnabled) getString(OsmAndR.string.shared_string_yes) else getString(OsmAndR.string.shared_string_no)
        }

        findPreference<Preference>("nautical_hardware_health")?.apply {
            setThemedIcon(OsmAndR.drawable.ic_action_additional_option)
            setOnPreferenceClickListener {
                this@NauticalConnectionSettings.fragment.showHardwareStatsScreen()
                true
            }
        }
    }

    fun updateHardwareVisibility(source: net.osmand.plus.settings.enums.NmeaSource) {
        findPreference<Preference>(settings.NAUTICAL_BT_DEVICE_ADDRESS.id)?.isVisible = (source == net.osmand.plus.settings.enums.NmeaSource.BLUETOOTH)
        findPreference<Preference>(settings.NAUTICAL_USB_DEVICE_NAME.id)?.isVisible = (source == net.osmand.plus.settings.enums.NmeaSource.USB)
        findPreference<Preference>(settings.NAUTICAL_NMEA_BAUD_RATE.id)?.isVisible = (source == net.osmand.plus.settings.enums.NmeaSource.USB)
    }
}
