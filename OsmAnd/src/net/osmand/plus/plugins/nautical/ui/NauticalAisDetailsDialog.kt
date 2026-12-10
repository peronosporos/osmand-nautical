package net.osmand.plus.plugins.nautical.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import net.osmand.plus.R
import net.osmand.plus.activities.MapActivity
import net.osmand.plus.base.BaseBottomSheetDialogFragment
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.AisCpaThreatRules
import net.osmand.plus.plugins.nautical.engine.NauticalAisManager
import net.osmand.plus.plugins.nautical.ui.widgets.NauticalVhfBottomSheet
import net.osmand.shared.aistracker.AisObjType
import net.osmand.shared.aistracker.AisObject
import net.osmand.shared.aistracker.AisObjectConstants
import java.util.Locale

class NauticalAisDetailsDialog : BaseBottomSheetDialogFragment() {

    override fun getThemeUsageContext(): net.osmand.plus.settings.enums.ThemeUsageContext {
        return net.osmand.plus.settings.enums.ThemeUsageContext.APP
    }

    private var mmsi: Int = 0

    companion object {
        const val TAG = "NauticalAisDetailsDialog"
        private const val ARG_MMSI = "arg_mmsi"

        fun show(manager: androidx.fragment.app.FragmentManager, mmsi: Int) {
            if (manager.isStateSaved) return
            if (manager.findFragmentByTag(TAG) == null) {
                val fragment = NauticalAisDetailsDialog()
                fragment.arguments = Bundle().apply { putInt(ARG_MMSI, mmsi) }
                fragment.show(manager, TAG)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mmsi = arguments?.getInt(ARG_MMSI) ?: 0
    }

    override fun onStart() {
        super.onStart()
        // Dialog windows escape the map activity red filter; apply the shared
        // night treatment (red filter + dimmed brightness) to this sheet.
        NauticalNightWindowHelper.applyToDialog(dialog)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        val view = themedInflater.inflate(R.layout.dialog_nautical_ais_details, container, false)
        val ais = NauticalPlugin.getAisObject(mmsi)
        if (ais != null) {
            updateView(view, ais)

            viewLifecycleOwner.lifecycleScope.launch {
                NauticalPlugin.getInstance()?.aisManager?.aisEvents?.filter {
                    (it is NauticalAisManager.AisEvent.Updated) && it.obj.mmsi == mmsi
                }?.collect { event ->
                    updateView(view, (event as NauticalAisManager.AisEvent.Updated).obj)
                }
            }
        } else {
            dismiss()
        }
        return view
    }

    private fun updateView(view: View, ais: AisObject) {
        val base = runCatching { requireActivity() }.getOrNull() ?: requireContext()
        val themedCtx = androidx.appcompat.view.ContextThemeWrapper(base, R.style.OsmandLightTheme)
        val plugin = NauticalPlugin.getInstance()
        val aisManager = plugin?.aisManager
        val unknown = getString(R.string.shared_string_none)
        val na = getString(R.string.nautical_not_available)

        // Header: Icon, Name, MMSI, Call Sign, IMO
        val imgIcon = view.findViewById<ImageView>(R.id.img_vessel_icon)
        val iconRes = selectBitmap(ais.objectClass)
        val iconColor = selectColor(ais.objectClass)
        val iconDrawable = ContextCompat.getDrawable(themedCtx, iconRes)?.mutate()
        if (iconColor != 0) {
            iconDrawable?.colorFilter = PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
        }
        imgIcon?.setImageDrawable(iconDrawable)

        val shipName = ais.shipName?.trim()
        val txtShipName = view.findViewById<TextView>(R.id.txt_ship_name)
        txtShipName.text = if (!shipName.isNullOrEmpty()) shipName else getString(R.string.nautical_ais_details_mmsi, ais.mmsi)

        val country = AisMidCountries.countryForMmsi(ais.mmsi)
        val mmsiSb = StringBuilder(getString(R.string.nautical_ais_details_mmsi, ais.mmsi))
        if (!ais.callSign.isNullOrEmpty()) {
            mmsiSb.append(" • ").append(getString(R.string.nautical_ais_details_callsign, ais.callSign))
        }
        if (!country.isNullOrEmpty()) {
            mmsiSb.append(" • ").append(getString(R.string.nautical_ais_details_flag_fmt, country))
        }
        if (ais.imo != 0) {
            mmsiSb.append(" • ").append(getString(R.string.nautical_ais_details_imo, ais.imo.toString()))
        }
        val txtMmsi = view.findViewById<TextView>(R.id.txt_mmsi_callsign)
        txtMmsi.text = mmsiSb.toString()

        val shipType = ais.getShipTypeString()
        val isClassB = ais.msgTypes.any { it in setOf(18, 19, 24) }
        view.findViewById<TextView>(R.id.txt_ship_type_badge).text = if (shipType.isNotEmpty()) shipType else "Class ${if (isClassB) "B" else "A"}"

        // Threat / CPA Warning
        val cpaWarningLayout = view.findViewById<LinearLayout>(R.id.layout_cpa_warning)
        val txtCpaWarning = view.findViewById<TextView>(R.id.txt_cpa_warning_text)
        val isDanger = checkDanger(ais, plugin)
        if (isDanger && ais.cpa.valid) {
            cpaWarningLayout.visibility = View.VISIBLE
            val tcpaMin = ais.cpa.tcpa * 60.0
            txtCpaWarning.text = getString(R.string.nautical_ais_collision_warning_fmt, ais.cpa.cpa, tcpaMin)
        } else {
            cpaWarningLayout.visibility = View.GONE
        }

        // Metrics Grid
        val sogStr = if (ais.sog != AisObjectConstants.INVALID_SOG) getString(R.string.nautical_ais_details_sog, String.format(Locale.US, "%.1f kn", ais.sog)) else getString(R.string.nautical_ais_details_sog, na)
        view.findViewById<TextView>(R.id.txt_sog).text = sogStr

        val cogStr = if (ais.cog != AisObjectConstants.INVALID_COG) getString(R.string.nautical_ais_details_cog, String.format(Locale.US, "%.0f°", ais.cog)) else getString(R.string.nautical_ais_details_cog, na)
        view.findViewById<TextView>(R.id.txt_cog).text = cogStr

        val hdgStr = if (ais.heading != AisObjectConstants.INVALID_HEADING) getString(R.string.nautical_ais_details_hdg, String.format(Locale.US, "%d°", ais.heading)) else getString(R.string.nautical_ais_details_hdg, na)
        view.findViewById<TextView>(R.id.txt_heading).text = hdgStr

        val rotStr = if (ais.rot != AisObjectConstants.INVALID_ROT && ais.rot != 0.0) getString(R.string.nautical_ais_details_rot, String.format(Locale.US, "%.1f°/m", ais.rot)) else getString(R.string.nautical_ais_details_rot, na)
        view.findViewById<TextView>(R.id.txt_rot).text = rotStr

        // Range and Bearing from own ship
        val ownLoc = plugin?.application?.locationProvider?.lastKnownLocation
        val pos = ais.position
        // Range also feeds the CPA chip classification below; MAX_VALUE
        // keeps the close-and-fast caution rule off when range is unknown.
        var threatRangeMeters = Double.MAX_VALUE
        if (ownLoc != null && pos != null) {
            val targetLoc = net.osmand.Location("AIS").apply {
                latitude = pos.latitude
                longitude = pos.longitude
            }
            val distNm = ownLoc.distanceTo(targetLoc) / 1852.0
            threatRangeMeters = distNm * 1852.0
            val bearingDeg = (ownLoc.bearingTo(targetLoc) + 360f) % 360f
            val rangeStr = getString(R.string.nautical_fmt_nm2, distNm)
            val bearingStr = String.format(Locale.US, "%03.0f°", bearingDeg)
            view.findViewById<TextView>(R.id.txt_range_bearing).text = getString(R.string.nautical_ais_range_bearing, rangeStr, bearingStr)
        } else {
            view.findViewById<TextView>(R.id.txt_range_bearing).text = getString(R.string.nautical_ais_range_bearing, na, na)
        }

        val txtCpa = view.findViewById<TextView>(R.id.txt_cpa_tcpa)
        if (ais.cpa.valid) {
            val cpaNm = ais.cpa.cpa
            val tcpaMin = ais.cpa.tcpa * 60.0
            txtCpa.text = getString(R.string.nautical_ais_cpa_tcpa_fmt, cpaNm, tcpaMin)

            // Chip level follows the same shared classification as the
            // target list badge (previously hardcoded 0.5/1.5 NM bands
            // that could disagree with the danger banner above).
            val validSog = if (ais.sog != AisObjectConstants.INVALID_SOG && ais.sog >= 0.0) ais.sog else null
            val chipLevel = AisThreatClassifier.classify(
                isCpaDanger = isDanger,
                cpaNm = cpaNm.toDouble(),
                tcpaSeconds = ais.cpa.tcpa * 3600.0,
                sogKnots = validSog,
                rangeMeters = threatRangeMeters,
                cpaWarningDistanceNm = plugin?.aisCpaWarningDistance?.get()?.toDouble() ?: 1.0
            )
            val chipBgColor = when (chipLevel) {
                AisThreatLevel.DANGER -> ContextCompat.getColor(requireContext(), R.color.nautical_status_red)
                AisThreatLevel.CAUTION -> ContextCompat.getColor(requireContext(), R.color.nautical_status_orange)
                AisThreatLevel.SAFE -> ContextCompat.getColor(requireContext(), R.color.nautical_status_green)
            }
            txtCpa.setBackgroundResource(R.drawable.btn_active_light)
            txtCpa.backgroundTintList = ColorStateList.valueOf(chipBgColor)
            txtCpa.setTextColor(Color.WHITE)
        } else {
            txtCpa.text = txtCpa.context.getString(R.string.nautical_cpa_fmt, na)
            txtCpa.background = null
            txtCpa.setTextColor(net.osmand.plus.utils.AndroidUtils.getColorFromAttr(requireContext(), android.R.attr.textColorSecondary))
        }

        view.findViewById<TextView>(R.id.txt_status).text = getString(R.string.nautical_ais_details_status, ais.getNavStatusString().ifEmpty { na })

        val totalLen = ais.dimensionToBow + ais.dimensionToStern
        val totalBeam = ais.dimensionToPort + ais.dimensionToStarboard
        val dimStr = if (totalLen > 0 && totalBeam > 0) "${totalLen}m x ${totalBeam}m" else na
        view.findViewById<TextView>(R.id.txt_dimensions).text = getString(R.string.nautical_ais_details_dimensions, dimStr)

        val draughtStr = if (ais.draught > 0) String.format(Locale.US, "%.1f m", ais.draught) else na
        view.findViewById<TextView>(R.id.txt_draught).text = getString(R.string.nautical_ais_details_draught, draughtStr)

        view.findViewById<TextView>(R.id.txt_destination).text = getString(R.string.nautical_ais_details_destination, ais.destination ?: unknown)

        // M.1371-5 ETA not-available sentinels: month/day 0, hour 24, minute 60
        // (AisObjectConstants.INVALID_ETA*). A partial ETA degrades honestly to
        // date-only instead of printing nonsense like "24:60".
        val etaStr = if (ais.etaMon != 0) {
            val date = if (ais.etaDay != 0) {
                String.format(Locale.US, "%02d-%02d", ais.etaMon, ais.etaDay)
            } else {
                String.format(Locale.US, "%02d", ais.etaMon)
            }
            if (ais.etaHour != 24 && ais.etaMin != 60) {
                String.format(Locale.US, "%s %02d:%02d", date, ais.etaHour, ais.etaMin)
            } else date
        } else na
        view.findViewById<TextView>(R.id.txt_eta).text = getString(R.string.nautical_ais_details_eta, etaStr)

        val posStr = if (pos != null) String.format(Locale.US, "%.4f, %.4f", pos.latitude, pos.longitude) else unknown
        // Surface only degraded fixes: low position accuracy (EB2-12) and
        // long-range position latency >5 s (EB2-13) are appended to the
        // position row; high accuracy and fresh latency are the expected
        // defaults and stay silent. Generic strings are reused because res/
        // is out of scope for this batch.
        val posSb = StringBuilder(posStr)
        val extras = aisManager?.getAisExtras(ais.mmsi)
        if (pos != null && extras?.isPositionAccurate == false) {
            posSb.append(" • ").append(getString(R.string.accuracy)).append(": ").append(getString(R.string.rendering_value_low_name))
        }
        if (pos != null && extras?.positionLatencyHigh == true) {
            posSb.append(" • ").append(getString(R.string.nautical_integrity_stale))
        }
        view.findViewById<TextView>(R.id.txt_position).text = getString(R.string.nautical_ais_details_position, posSb.toString())

        // Actions
        view.findViewById<MaterialButton>(R.id.btn_show_on_map).setOnClickListener {
            if (pos != null) {
                val activity = activity as? MapActivity
                activity?.mapView?.setLatLon(pos.latitude, pos.longitude)
                if ((activity?.mapView?.zoom ?: 0) < 14) {
                    activity?.mapView?.setIntZoom(15)
                }
                plugin?.aisAisLayer?.setFollowedTarget(null)
            }
            dismiss()
        }

        view.findViewById<MaterialButton>(R.id.btn_follow_target).setOnClickListener {
            plugin?.aisAisLayer?.setFollowedTarget(ais.mmsi)
            if (pos != null) {
                val activity = activity as? MapActivity
                activity?.mapView?.setLatLon(pos.latitude, pos.longitude)
                if ((activity?.mapView?.zoom ?: 0) < 14) {
                    activity?.mapView?.setIntZoom(15)
                }
            }
            dismiss()
        }

        view.findViewById<MaterialButton>(R.id.btn_vhf_callout).setOnClickListener {
            val activity = activity as? MapActivity
            if (activity != null) {
                NauticalPlugin.engine?.sendDelta("communication.vhf.channel", "16")
                NauticalPlugin.engine?.sendDelta("communication.vhf.dscTarget", ais.mmsi.toString())
                NauticalVhfBottomSheet.show(activity.supportFragmentManager)
            }
            dismiss()
        }

        view.findViewById<MaterialButton>(R.id.btn_copy_mmsi).setOnClickListener {
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText("AIS MMSI", ais.mmsi.toString())
            clipboard?.setPrimaryClip(clip)
            plugin?.application?.showToastMessage(R.string.nautical_mmsi_copied, ais.mmsi)
        }

        val imgBuddyStar = view.findViewById<ImageView>(R.id.img_buddy_star)
        val btnBuddy = view.findViewById<MaterialButton>(R.id.btn_toggle_buddy)

        fun updateBuddyUi(buddy: Boolean) {
            if (buddy) {
                imgBuddyStar?.setImageResource(R.drawable.ic_action_favorite)
                imgBuddyStar?.setColorFilter(ContextCompat.getColor(requireContext(), R.color.nautical_ais_buddy_gold), PorterDuff.Mode.SRC_IN)
                btnBuddy?.setText(R.string.nautical_remove_from_buddies)
                btnBuddy?.setIconResource(R.drawable.ic_action_favorite)
            } else {
                imgBuddyStar?.setImageResource(R.drawable.ic_action_favorite_stroke)
                val iconSecondary = net.osmand.plus.utils.AndroidUtils.getColorFromAttr(requireContext(), R.attr.icon_color_secondary)
                imgBuddyStar?.setColorFilter(iconSecondary, PorterDuff.Mode.SRC_IN)
                btnBuddy?.setText(R.string.nautical_add_to_buddies)
                btnBuddy?.setIconResource(R.drawable.ic_action_favorite_stroke)
            }
        }

        val isBuddy = (NauticalPlugin.engine?.getCurrentState()?.aisBuddies?.contains(ais.mmsi) == true) ||
                (aisManager?.isBuddy(ais.mmsi) == true)
        updateBuddyUi(isBuddy)

        fun performBuddyToggle() {
            val isCurrentBuddy = (NauticalPlugin.engine?.getCurrentState()?.aisBuddies?.contains(ais.mmsi) == true) ||
                    (aisManager?.isBuddy(ais.mmsi) == true)
            val newBuddyState = if (isCurrentBuddy) {
                aisManager?.removeBuddy(ais.mmsi) ?: false
            } else {
                aisManager?.addBuddy(ais.mmsi) ?: true
            }
            updateBuddyUi(newBuddyState)
            val vesselName = ais.shipName?.trim().takeIf { !it.isNullOrEmpty() } ?: getString(R.string.nautical_mmsi_fmt, ais.mmsi.toString())
            if (newBuddyState) {
                plugin?.application?.showToastMessage(getString(R.string.nautical_added_to_buddies, vesselName))
            } else {
                plugin?.application?.showToastMessage(getString(R.string.nautical_removed_from_buddies, vesselName))
            }
            plugin?.application?.osmandMap?.refreshMap()
        }

        imgBuddyStar?.setOnClickListener {
            performBuddyToggle()
        }

        val btnTrack = view.findViewById<MaterialButton>(R.id.btn_toggle_track)
        val isTrackOn = aisManager?.isTrackEnabled(ais.mmsi) ?: false
        btnTrack.text = if (isTrackOn) getString(R.string.nautical_hide_track) else getString(R.string.nautical_show_track)
        btnTrack.setOnClickListener {
            val newTrackState = aisManager?.toggleTrack(ais.mmsi) ?: false
            btnTrack.text = if (newTrackState) getString(R.string.nautical_hide_track) else getString(R.string.nautical_show_track)
        }

        btnBuddy.setOnClickListener {
            performBuddyToggle()
        }

        view.findViewById<MaterialButton>(R.id.btn_view_buddies)?.setOnClickListener {
            val activity = activity as? MapActivity
            if (activity != null) {
                NauticalBuddyListFragment.show(activity.supportFragmentManager)
            }
            dismiss()
        }

        view.findViewById<MaterialButton>(R.id.btn_set_cpa_alarm).setOnClickListener {
            val ctx = requireContext()
            val input = android.widget.EditText(ctx).apply {
                hint = ctx.getString(R.string.nautical_cpa_threshold_hint)
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(plugin?.aisCpaWarningDistance?.get()?.toString() ?: "1.0")
            }
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.nautical_set_cpa_alarm)
                .setMessage(ctx.getString(R.string.nautical_cpa_threshold_msg_fmt, ais.shipName ?: ctx.getString(R.string.nautical_mmsi_fmt, ais.mmsi)))
                .setView(input)
                .setPositiveButton(R.string.shared_string_save) { _, _ ->
                    val dist = input.text.toString().toDoubleOrNull()
                    if (dist != null && plugin != null) {
                        plugin.aisCpaWarningDistance.set(dist.toFloat())
                        plugin.application.showToastMessage(plugin.application.getString(net.osmand.plus.R.string.nautical_toast_cpa_threshold_set, dist.toString()))
                    }
                }
                .setNegativeButton(R.string.shared_string_cancel, null)
                .showWithNightTreatment()
        }
    }


    private fun checkDanger(ais: AisObject, plugin: NauticalPlugin?): Boolean {
        val extras = plugin?.aisManager?.getAisExtras(ais.mmsi)
        if (extras?.hasCpaWarning == true) return true
        if (!ais.cpa.valid || !ais.isMovable() || plugin == null) return false
        val cpaDist = plugin.aisCpaWarningDistance.get().toDouble()
        val cpaWarningTimeMinutes = plugin.aisCpaWarningTime.get().toDouble()
        val tcpaSec = ais.cpa.tcpa * 3600.0
        return (ais.cpa.tcpa > 0 && AisCpaThreatRules.isThreat(ais.cpa.cpa.toDouble(), tcpaSec, cpaDist, cpaWarningTimeMinutes) && ais.cpa.t1 >= 0 && ais.cpa.t2 >= 0)
    }

    private fun selectBitmap(type: AisObjType): Int {
        return when (type) {
            AisObjType.AIS_VESSEL,
            AisObjType.AIS_VESSEL_SPORT,
            AisObjType.AIS_VESSEL_FAST,
            AisObjType.AIS_VESSEL_PASSENGER,
            AisObjType.AIS_VESSEL_FREIGHT,
            AisObjType.AIS_VESSEL_COMMERCIAL,
            AisObjType.AIS_VESSEL_AUTHORITIES,
            AisObjType.AIS_VESSEL_SAR,
            AisObjType.AIS_VESSEL_OTHER,
            AisObjType.AIS_INVALID -> R.drawable.mm_ais_vessel
            AisObjType.AIS_LANDSTATION -> R.drawable.mm_ais_land
            AisObjType.AIS_AIRPLANE -> R.drawable.mm_ais_plane
            AisObjType.AIS_SART -> R.drawable.mm_ais_sar
            AisObjType.AIS_ATON -> R.drawable.mm_ais_aton
            AisObjType.AIS_ATON_VIRTUAL -> R.drawable.mm_ais_aton_virt
        }
    }

    // AIS type color scheme shared with the map drawable and target picker.
    private fun selectColor(type: AisObjType): Int {
        fun c(resId: Int) = ContextCompat.getColor(requireContext(), resId)
        return when (type) {
            AisObjType.AIS_VESSEL -> c(R.color.nautical_ais_type_vessel)
            AisObjType.AIS_VESSEL_SPORT -> c(R.color.nautical_ais_type_sport)
            AisObjType.AIS_VESSEL_FAST -> c(R.color.nautical_ais_type_fast)
            AisObjType.AIS_VESSEL_PASSENGER -> c(R.color.nautical_ais_type_passenger)
            AisObjType.AIS_VESSEL_FREIGHT -> c(R.color.nautical_ais_type_freight)
            AisObjType.AIS_VESSEL_COMMERCIAL -> c(R.color.nautical_ais_type_commercial)
            AisObjType.AIS_VESSEL_AUTHORITIES -> c(R.color.nautical_ais_type_authorities)
            AisObjType.AIS_VESSEL_SAR -> c(R.color.nautical_ais_type_sar_vessel)
            AisObjType.AIS_VESSEL_OTHER -> c(R.color.nautical_ais_type_other)
            AisObjType.AIS_LANDSTATION -> c(R.color.nautical_ais_type_land)
            AisObjType.AIS_AIRPLANE -> c(R.color.nautical_ais_type_airplane)
            AisObjType.AIS_SART -> c(R.color.nautical_ais_type_sart)
            AisObjType.AIS_ATON, AisObjType.AIS_ATON_VIRTUAL -> c(R.color.nautical_ais_type_aton)
            else -> 0
        }
    }
}
