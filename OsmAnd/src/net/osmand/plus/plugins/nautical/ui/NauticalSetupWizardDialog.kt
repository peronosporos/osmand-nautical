package net.osmand.plus.plugins.nautical.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.plus.R
import net.osmand.plus.base.BaseMaterialBottomSheetDialogFragment
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.discovery.SignalKDiscoveryManager
import net.osmand.plus.plugins.nautical.network.SignalKRestService
import net.osmand.plus.settings.enums.VesselType

class NauticalSetupWizardDialog : BaseMaterialBottomSheetDialogFragment() {

    private var currentStep = 0
    private lateinit var switcher: ViewFlipper
    private lateinit var btnNext: Button
    private lateinit var btnBack: Button

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        return inflater.inflate(R.layout.dialog_nautical_setup_wizard, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        switcher = view.findViewById(R.id.step_switcher)
        btnNext = view.findViewById(R.id.btn_next)
        btnBack = view.findViewById(R.id.btn_back)

        val vesselTypeSpinner = view.findViewById<AutoCompleteTextView>(R.id.vessel_type_spinner)
        val vesselDraftEdit = view.findViewById<EditText>(R.id.vessel_draft)
        val vesselAirDraftEdit = view.findViewById<EditText>(R.id.vessel_air_draft)
        val vesselMmsiEdit = view.findViewById<EditText>(R.id.vessel_mmsi)
        val serverIpEdit = view.findViewById<EditText>(R.id.server_ip)
        val serverPortEdit = view.findViewById<EditText>(R.id.server_port)
        val serverSecureSwitch = view.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.server_secure)
        val authTokenLayout = view.findViewById<View>(R.id.auth_token_layout)
        val authTokenEdit = view.findViewById<EditText>(R.id.auth_token)
        val btnDiscovery = view.findViewById<Button>(R.id.btn_discovery)
        val btnTestConnection = view.findViewById<Button>(R.id.btn_test_connection)

        val nmeaSourceSpinner = view.findViewById<AutoCompleteTextView>(R.id.nmea_source_spinner)
        // U41: the spinners previously showed raw developer-facing enum names
        // ("SIGNALK", "CONVENTIONAL"), ignoring the localized titles the
        // enums already carry; the wizard now displays and parses those
        // localized titles so the step reads correctly in every locale.
        val nmeaSources = net.osmand.plus.settings.enums.NmeaSource.entries.map { getString(it.getTitleId()) }
        val nmeaAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, nmeaSources)
        nmeaSourceSpinner.setAdapter(nmeaAdapter)
        nmeaSourceSpinner.setText(getString(settings.NAUTICAL_NMEA_SOURCE.get().getTitleId()), false)

        // Setup Vessel Type Spinner
        val types = VesselType.entries.map { getString(it.getTitleId()) }
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, types)
        vesselTypeSpinner.setAdapter(adapter)
        vesselTypeSpinner.setText(getString(settings.NAUTICAL_VESSEL_TYPE.get().getTitleId()), false)

        val savedState = savedInstanceState
        vesselDraftEdit.setText(savedState?.getString(WIZARD_DRAFT) ?: settings.NAUTICAL_VESSEL_DRAFT.get().toString())
        vesselAirDraftEdit.setText(savedState?.getString(WIZARD_AIR_DRAFT) ?: settings.NAUTICAL_AIR_DRAFT.get().toString())
        vesselMmsiEdit.setText(savedState?.getString(WIZARD_MMSI) ?: settings.NAUTICAL_AIS_OWN_MMSI.get().toString())
        serverIpEdit.setText(savedState?.getString(WIZARD_SERVER_IP) ?: settings.NAUTICAL_SERVER_IP.get())
        serverPortEdit.setText(savedState?.getString(WIZARD_SERVER_PORT) ?: settings.NAUTICAL_SERVER_PORT.get())
        serverSecureSwitch.isChecked = savedState?.getBoolean(WIZARD_SERVER_SECURE)
            ?: settings.NAUTICAL_USE_SECURE_CONNECTION.get()
        authTokenLayout.visibility = if (serverSecureSwitch.isChecked) View.VISIBLE else View.GONE
        authTokenEdit.setText(savedState?.getString(WIZARD_AUTH_TOKEN) ?: settings.NAUTICAL_SIGNAL_K_AUTH_TOKEN.get())

        // U41: the wizard step was lost on recreation (rotation), silently
        // restarting the user at step 0; restore it.
        currentStep = savedState?.getInt(WIZARD_STEP, 0) ?: 0
        if (currentStep > 0) {
            switcher.displayedChild = currentStep
            updateButtons()
        }

        serverSecureSwitch.setOnCheckedChangeListener { _, isChecked ->
            authTokenLayout.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        view.findViewById<Button>(R.id.btn_optimize_battery).setOnClickListener {
            NauticalPlugin.getInstance()?.let { plugin ->
                settings.NAUTICAL_RECEIVE_IN_BACKGROUND.set(true)
                plugin.checkBatteryOptimization()
            }
        }

        btnNext.setOnClickListener {
            if (currentStep == 0) {
                val draft = vesselDraftEdit.text.toString().toFloatOrNull() ?: 0f
                val mmsiText = vesselMmsiEdit.text.toString()
                val mmsi = mmsiText.toIntOrNull() ?: 0
                if (draft <= 0) {
                    app.showToastMessage(R.string.nautical_error_invalid_draft)
                    return@setOnClickListener
                }
                if (mmsiText.length != 9 || mmsi == 0) {
                    app.showToastMessage(R.string.shared_string_invalid_value) // Or a more specific message if available
                    return@setOnClickListener
                }
            }

            if (currentStep < 2) {
                currentStep++
                switcher.showNext()
                updateButtons()
            } else {
                // Save everything and finish
                val typedType = vesselTypeSpinner.text.toString().trim()
                val selectedType = VesselType.entries.find { getString(it.getTitleId()) == typedType }
                    ?: settings.NAUTICAL_VESSEL_TYPE.get().also {
                        app.showToastMessage(R.string.shared_string_invalid_value)
                    }
                val typedNmea = nmeaSourceSpinner.text.toString().trim()
                val selectedNmea = net.osmand.plus.settings.enums.NmeaSource.entries.find { getString(it.getTitleId()) == typedNmea }
                    ?: settings.NAUTICAL_NMEA_SOURCE.get().also {
                        app.showToastMessage(R.string.shared_string_invalid_value)
                    }
                val draft = vesselDraftEdit.text.toString().toFloatOrNull() ?: 2.0f
                val airDraft = vesselAirDraftEdit.text.toString().toFloatOrNull() ?: 15.0f
                val mmsi = vesselMmsiEdit.text.toString().toIntOrNull() ?: 0
                val ip = serverIpEdit.text.toString()
                val port = serverPortEdit.text.toString()
                val secure = serverSecureSwitch.isChecked
                val token = authTokenEdit.text.toString()

                settings.NAUTICAL_VESSEL_TYPE.set(selectedType)
                settings.NAUTICAL_NMEA_SOURCE.set(selectedNmea)
                settings.NAUTICAL_VESSEL_DRAFT.set(draft)
                settings.NAUTICAL_AIR_DRAFT.set(airDraft)
                settings.NAUTICAL_AIS_OWN_MMSI.set(mmsi)
                settings.NAUTICAL_SERVER_IP.set(ip)
                settings.NAUTICAL_SERVER_PORT.set(port)
                settings.NAUTICAL_USE_SECURE_CONNECTION.set(secure)
                settings.NAUTICAL_SIGNAL_K_AUTH_TOKEN.set(token)
                settings.NAUTICAL_SETUP_WIZARD_COMPLETED.set(true)

                val plugin = net.osmand.plus.plugins.nautical.NauticalPlugin.getInstance()
                plugin?.updateNmeaSource()
                plugin?.reconnect()
                dismiss()
            }
        }

        btnBack.setOnClickListener {
            if (currentStep > 0) {
                currentStep--
                switcher.showPrevious()
                updateButtons()
            }
        }

        btnDiscovery.setOnClickListener {
            showDiscoveryDialog(serverIpEdit, serverPortEdit, serverSecureSwitch)
        }

        btnTestConnection.setOnClickListener {
            testConnection(serverIpEdit.text.toString(), serverPortEdit.text.toString(), serverSecureSwitch.isChecked, authTokenEdit.text.toString())
        }
    }

    private fun showDiscoveryDialog(ipEdit: EditText, portEdit: EditText, secureSwitch: com.google.android.material.switchmaterial.SwitchMaterial) {
        val manager = SignalKDiscoveryManager(requireContext())
        manager.startDiscovery()

        val builder = MaterialAlertDialogBuilder(requireContext())
        builder.setTitle(R.string.nautical_discovery_searching)

        val adapter = ArrayAdapter<String>(requireContext(), android.R.layout.simple_list_item_1)
        builder.setAdapter(adapter) { _, which ->
            val server = manager.discoveredServers.value[which]
            ipEdit.setText(server.host)
            portEdit.setText(server.port.toString())
            secureSwitch.isChecked = server.isWebSocket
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
                        dialog.setTitle(getString(R.string.nautical_discovery_searching))
                    } else {
                        dialog.setTitle(getString(R.string.nautical_discovery_select_server))
                        servers.forEach { adapter.add("${it.name} (${it.host})") }
                    }
                    adapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun testConnection(ip: String, port: String, secure: Boolean, token: String) {
        if (ip.isBlank()) {
            app.showToastMessage(R.string.nautical_wizard_err_empty_ip)
            return
        }

        lifecycleScope.launch {
            try {
                val plugin = NauticalPlugin.getInstance() ?: return@launch
                val client = plugin.okHttpClient ?: plugin.application.let {
                    // Create temporary client if plugin hasn't initialized it yet
                    okhttp3.OkHttpClient.Builder()
                        .connectTimeout(java.time.Duration.ofSeconds(5))
                        .build()
                }
                
                val protocol = if (secure) "https" else "http"
                val baseUrl = "$protocol://$ip:$port"
                val restService = SignalKRestService.create(baseUrl, client)
                
                if (restService == null) {
                    app.showToastMessage(getString(R.string.nautical_connection_test_failed, getString(R.string.nautical_wizard_err_invalid_url)))
                    return@launch
                }

                val response = try {
                    restService.getVesselSelf()
                } catch (e: Exception) {
                    app.showToastMessage(getString(R.string.nautical_connection_test_failed, e.localizedMessage ?: getString(R.string.nautical_wizard_err_network)))
                    return@launch
                }

                if (response.isSuccessful) {
                    app.showToastMessage(R.string.nautical_connection_test_success)
                } else {
                    val errorMsg = when(response.code()) {
                        401 -> getString(R.string.nautical_wizard_err_unauthorized)
                        404 -> getString(R.string.nautical_wizard_err_not_found)
                        else -> "HTTP ${response.code()}"
                    }
                    app.showToastMessage(getString(R.string.nautical_connection_test_failed, errorMsg))
                }
            } catch (e: Exception) {
                app.showToastMessage(getString(R.string.nautical_connection_test_failed, e.message ?: getString(R.string.nautical_wizard_err_unknown)))
            }
        }
    }

    private fun updateButtons() {
        btnBack.visibility = if (currentStep == 0) View.GONE else View.VISIBLE
        btnNext.text = if (currentStep == 2) getString(R.string.nautical_wizard_finish) else getString(R.string.nautical_wizard_next)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(WIZARD_STEP, currentStep)
        view?.let { v ->
            outState.putString(WIZARD_DRAFT, v.findViewById<EditText>(R.id.vessel_draft)?.text?.toString())
            outState.putString(WIZARD_AIR_DRAFT, v.findViewById<EditText>(R.id.vessel_air_draft)?.text?.toString())
            outState.putString(WIZARD_MMSI, v.findViewById<EditText>(R.id.vessel_mmsi)?.text?.toString())
            outState.putString(WIZARD_SERVER_IP, v.findViewById<EditText>(R.id.server_ip)?.text?.toString())
            outState.putString(WIZARD_SERVER_PORT, v.findViewById<EditText>(R.id.server_port)?.text?.toString())
            outState.putBoolean(WIZARD_SERVER_SECURE, v.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(R.id.server_secure)?.isChecked == true)
            outState.putString(WIZARD_AUTH_TOKEN, v.findViewById<EditText>(R.id.auth_token)?.text?.toString())
        }
    }

    companion object {
        const val TAG = "NauticalSetupWizardDialog"
        private const val WIZARD_STEP = "nautical_wizard_step"
        private const val WIZARD_DRAFT = "nautical_wizard_draft"
        private const val WIZARD_AIR_DRAFT = "nautical_wizard_air_draft"
        private const val WIZARD_MMSI = "nautical_wizard_mmsi"
        private const val WIZARD_SERVER_IP = "nautical_wizard_server_ip"
        private const val WIZARD_SERVER_PORT = "nautical_wizard_server_port"
        private const val WIZARD_SERVER_SECURE = "nautical_wizard_server_secure"
        private const val WIZARD_AUTH_TOKEN = "nautical_wizard_auth_token"
        fun show(fm: androidx.fragment.app.FragmentManager) {
            if (fm.isStateSaved) return
            NauticalSetupWizardDialog().show(fm, TAG)
        }
    }
}
