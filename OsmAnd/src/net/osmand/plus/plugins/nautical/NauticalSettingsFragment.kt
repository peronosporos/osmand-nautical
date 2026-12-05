package net.osmand.plus.plugins.nautical

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R as OsmAndR
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.discovery.SignalKDiscoveryManager
import net.osmand.plus.plugins.nautical.engine.SignalKUnitConverter
import net.osmand.plus.plugins.nautical.viewmodel.SailingPerformanceSettingsViewModel
import net.osmand.plus.settings.enums.NauticalDisplayMode
import net.osmand.plus.settings.enums.VesselContext
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.OnPreferenceChanged
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.plus.settings.preferences.EditTextPreferenceEx
import net.osmand.plus.settings.preferences.ListPreferenceEx
import net.osmand.plus.settings.preferences.SwitchPreferenceEx
import java.util.Locale
import net.osmand.plus.plugins.nautical.ui.showWithNightTreatment
import net.osmand.plus.plugins.nautical.ui.NauticalNightWindowHelper

class NauticalSettingsFragment : BaseSettingsFragment(), OnPreferenceChanged {

    private var discoveryManager: SignalKDiscoveryManager? = null
    internal val connectionSettings = NauticalConnectionSettings(this)
    internal val safetySettings = NauticalSafetySettings(this)
    private val sailingSettings = NauticalSailingSettings(this)
    private val commsSettings = NauticalCommsSettings(this)
    private val vesselSettings = NauticalVesselSettings(this)
    internal val screensSettings = NauticalScreensSettings(this)

    internal val osmandSettings get() = settings
    internal val hostApp get() = app

    private fun getSafeThemedContext(): Context {
        val base = activity ?: runCatching { requireActivity() }.getOrNull()
            ?: context ?: runCatching { requireContext() }.getOrNull()
        return net.osmand.plus.utils.UiUtilities.getThemedContext(base ?: app, isNightMode)
    }

    private fun Preference.setThemedIcon(resId: Int) {
        val themedCtx = getSafeThemedContext()
        try {
            icon = AppCompatResources.getDrawable(themedCtx, resId)
                ?: ContextCompat.getDrawable(themedCtx, resId)
        } catch (_: Exception) {
            try {
                icon = getContentIcon(resId)
            } catch (_: Exception) {
            }
        }
    }


    internal fun setThemedIconFor(preference: Preference, resId: Int) {
        preference.setThemedIcon(resId)
    }

    internal fun showHardwareStatsScreen() {
        showInstance(requireActivity(), SettingsScreenType.NAUTICAL_HARDWARE_STATS)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val isNightVision = NauticalPlugin.isNightVision(app)
        if (isNightVision) {
            val nightBg = ContextCompat.getColor(app, OsmAndR.color.nautical_night_vision_bg)
            view.setBackgroundColor(nightBg)
            listView?.setBackgroundColor(nightBg)
        }
    }

    override fun setupPreferences() {
        vesselSettings.setupDisplayCategory()
        vesselSettings.setupVesselContext()
        vesselSettings.setupModulesCategory()
        connectionSettings.setupConnectionCategory()
        vesselSettings.setupVesselCategory()
        vesselSettings.setupAutopilotTuningCategory()
        safetySettings.setupSafetyCategory()
        safetySettings.setupManeuverCategory()
        safetySettings.setupAnchorAdvancedCategory()
        sailingSettings.setupSailingCategory()
        sailingSettings.setupAisCategory()
        commsSettings.setupVhfCategory()
        commsSettings.setupNavtexCategory()
        commsSettings.setupLogbookCategory()
        commsSettings.setupChartOverlaysCategory()
        commsSettings.setupNmeaDiagnosticsCategory()
        commsSettings.setupCockpitErgonomicsCategory()
        vesselSettings.setupMaintenanceCategory()
        screensSettings.setupScreensCategory()

        screensSettings.updateSecureSettingsVisibility(settings.NAUTICAL_USE_SECURE_CONNECTION.get())
        connectionSettings.updateHardwareVisibility(settings.NAUTICAL_NMEA_SOURCE.get())
        screensSettings.updateModuleDetailsVisibility()
        connectionSettings.updateConnectionStatusSummaries()

        viewLifecycleOwner.lifecycleScope.launch {
            NauticalPlugin.engine?.marineStateFlow?.collectLatest { 
                connectionSettings.updateConnectionStatusSummaries()
            }
        }
    }

    /**
     * Localized Douglas sea state label ("3 - Slight"); the numeric scale
     * value stays canonical and is what gets persisted.
     */
    internal fun seaStateLabel(state: Int): String {
        val nameRes = when (state) {
            0 -> OsmAndR.string.nautical_sea_state_0
            1 -> OsmAndR.string.nautical_sea_state_1
            2 -> OsmAndR.string.nautical_sea_state_2
            3 -> OsmAndR.string.nautical_sea_state_3
            4 -> OsmAndR.string.nautical_sea_state_4
            5 -> OsmAndR.string.nautical_sea_state_5
            6 -> OsmAndR.string.nautical_sea_state_6
            7 -> OsmAndR.string.nautical_sea_state_7
            8 -> OsmAndR.string.nautical_sea_state_8
            9 -> OsmAndR.string.nautical_sea_state_9
            else -> OsmAndR.string.nautical_sea_state_9
        }
        return getString(OsmAndR.string.nautical_sea_state_fmt, state, getString(nameRes))
    }

    internal fun showDiscoveryDialog() {
        val manager = SignalKDiscoveryManager(requireContext())
        discoveryManager = manager
        manager.startDiscovery()

        val builder = MaterialAlertDialogBuilder(requireContext())
        builder.setTitle(OsmAndR.string.nautical_discovery_searching)
        
        val adapter = android.widget.ArrayAdapter<String>(requireContext(), android.R.layout.simple_list_item_1)
        builder.setAdapter(adapter) { _, which ->
            val server = manager.discoveredServers.value[which]
            settings.NAUTICAL_SERVER_IP.set(server.host)
            settings.NAUTICAL_SERVER_PORT.set(server.port.toString())
            settings.NAUTICAL_USE_SECURE_CONNECTION.set(server.isWebSocket) // Simplified heuristic
            onPreferenceChanged(settings.NAUTICAL_SERVER_IP.id)
            manager.stopDiscovery()
        }

        val dialog = builder.create()
        dialog.setOnDismissListener { manager.stopDiscovery() }
        NauticalNightWindowHelper.applyToDialog(dialog)
        dialog.show()

        lifecycleScope.launch {
            manager.discoveredServers.collectLatest { servers ->
                app.runInUIThread {
                    adapter.clear()
                    if (servers.isEmpty()) {
                        dialog.setTitle(getString(OsmAndR.string.nautical_discovery_searching))
                    } else {
                        dialog.setTitle(getString(OsmAndR.string.nautical_discovery_select_server))
                        servers.forEach { adapter.add("${it.name} (${it.host})") }
                    }
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private val preferenceEvents = NauticalPreferenceEvents(this)
    override fun onPreferenceClick(preference: Preference): Boolean =
        preferenceEvents.handlePreferenceClick(preference) || super.onPreferenceClick(preference)

    override fun onPreferenceChanged(prefId: String) = preferenceEvents.handlePreferenceChanged(prefId)

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean =
        preferenceEvents.handlePreferenceChange(preference, newValue, super.onPreferenceChange(preference, newValue))
}
