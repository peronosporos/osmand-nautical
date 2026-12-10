package net.osmand.plus.plugins.nautical.ui

import android.content.Context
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
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.AisCpaThreatRules
import net.osmand.plus.plugins.nautical.hazard.engine.NavtexMessage
import net.osmand.plus.plugins.nautical.s57.S57Object
import net.osmand.plus.settings.fragments.BaseSettingsFragment
import net.osmand.plus.settings.fragments.SettingsScreenType
import net.osmand.plus.utils.ColorUtilities
import net.osmand.shared.aistracker.AisObjType
import net.osmand.shared.aistracker.AisObject
import net.osmand.shared.aistracker.AisObjectConstants
import java.util.Locale

class NauticalTargetPicker : BottomSheetDialogFragment() {

    private var targets: List<Any> = emptyList()

    companion object {
        // Per-kind recreation storage (EB14-03): kinds preserves the original
        // interleaved order; AIS targets persist as MMSIs and are re-resolved
        // live on restore (no stale snapshots), Navtex/S-57 targets persist
        // as serialized snapshots. Unknown kinds cannot persist and are
        // skipped (none exist today; the arbitrator only feeds these three).
        private const val KEY_KINDS = "nautical_target_picker_kinds"
        private const val KEY_AIS_MMSIS = "nautical_target_picker_ais_mmsis"
        private const val KEY_NAVTEX_MESSAGES = "nautical_target_picker_navtex"
        private const val KEY_S57_OBJECTS = "nautical_target_picker_s57"
        private const val KIND_AIS = 0
        private const val KIND_NAVTEX = 1
        private const val KIND_S57 = 2

        fun newInstance(targets: List<Any>): NauticalTargetPicker {
            val fragment = NauticalTargetPicker()
            val kinds = mutableListOf<Int>()
            val aisMmsis = mutableListOf<Int>()
            val navtexMessages = mutableListOf<NavtexMessage>()
            val s57Objects = mutableListOf<S57Object>()
            targets.forEach { target ->
                when (target) {
                    is AisObject -> { kinds.add(KIND_AIS); aisMmsis.add(target.mmsi) }
                    is NavtexMessage -> { kinds.add(KIND_NAVTEX); navtexMessages.add(target) }
                    is S57Object -> { kinds.add(KIND_S57); s57Objects.add(target) }
                    else -> return@forEach
                }
            }
            val args = Bundle()
            args.putIntArray(KEY_KINDS, kinds.toIntArray())
            args.putIntArray(KEY_AIS_MMSIS, aisMmsis.toIntArray())
            if (navtexMessages.isNotEmpty()) args.putSerializable(KEY_NAVTEX_MESSAGES, ArrayList(navtexMessages))
            if (s57Objects.isNotEmpty()) args.putSerializable(KEY_S57_OBJECTS, ArrayList(s57Objects))
            fragment.arguments = args
            return fragment
        }
    }

    override fun onStart() {
        super.onStart()
        // Dialog windows escape the map activity red filter; apply the shared
        // night treatment (red filter + dimmed brightness) to this sheet.
        NauticalNightWindowHelper.applyToDialog(dialog)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val context = requireContext()
        targets = restoreTargets()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = dpToPx(context, 16f)
            setPadding(p, p, p, dpToPx(context, 20f))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // Header Title Row
        val headerLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, 0, 0, dpToPx(context, 12f))
        }

        val titleView = TextView(context).apply {
            text = getString(R.string.nautical_ais_targets_title) + " (${targets.size})"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerLayout.addView(titleView)

        val btnHeaderBuddies = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dpToPx(context, 36f))
            text = getString(R.string.nautical_ais_buddies_title)
            textSize = 12f
            setIconResource(R.drawable.ic_action_group_list)
            iconSize = dpToPx(context, 16f)
            setOnClickListener {
                dismiss()
                val mapActivity = activity as? net.osmand.plus.activities.MapActivity
                if (mapActivity != null) {
                    NauticalBuddyListFragment.show(mapActivity.supportFragmentManager)
                } else {
                    NauticalBuddyListFragment.show(parentFragmentManager)
                }
            }
        }
        headerLayout.addView(btnHeaderBuddies)
        root.addView(headerLayout)

        // Shortcut Action Buttons (Manage Buddies & Own Vessel Profile)
        val actionsLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, 0, 0, dpToPx(context, 12f))
        }

        val btnBuddies = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(context, 44f), 1f).apply {
                marginEnd = dpToPx(context, 8f)
            }
            text = getString(R.string.nautical_manage_buddies)
            textSize = 12f
            setIconResource(R.drawable.ic_action_favorite)
            iconSize = dpToPx(context, 18f)
            setOnClickListener {
                dismiss()
                val mapActivity = activity as? net.osmand.plus.activities.MapActivity
                if (mapActivity != null) {
                    NauticalBuddyListFragment.show(mapActivity.supportFragmentManager)
                } else {
                    NauticalBuddyListFragment.show(parentFragmentManager)
                }
            }
        }
        actionsLayout.addView(btnBuddies)

        val btnOwnVessel = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(context, 44f), 1f)
            text = getString(R.string.nautical_own_vessel_profile)
            textSize = 12f
            setIconResource(R.drawable.ic_action_sail_boat_dark)
            iconSize = dpToPx(context, 18f)
            setOnClickListener {
                dismiss()
                val mapActivity = activity as? net.osmand.plus.activities.MapActivity
                if (mapActivity != null) {
                    BaseSettingsFragment.showInstance(mapActivity, SettingsScreenType.AIS_SETTINGS)
                }
            }
        }
        actionsLayout.addView(btnOwnVessel)
        root.addView(actionsLayout)

        // Sort targets by Range / Distance ascending
        val ownLoc = NauticalPlugin.getInstance()?.application?.locationProvider?.lastKnownLocation
        val sortedTargets = targets.sortedBy { target ->
            val pos = (target as? AisObject)?.position
            if (pos != null && ownLoc != null) {
                val loc = net.osmand.Location("AIS").apply {
                    latitude = pos.latitude
                    longitude = pos.longitude
                }
                ownLoc.distanceTo(loc).toDouble()
            } else {
                Double.MAX_VALUE
            }
        }

        // Scrollable Target List Container
        val scrollView = NestedScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpToPx(context, 320f))
        }

        val listLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        sortedTargets.forEach { target ->
            listLayout.addView(createTargetRow(target))
        }
        scrollView.addView(listLayout)
        root.addView(scrollView)

        return root
    }

    // Restores the target list from the fragment arguments; identical code
    // path for first show and recreation (the plain field set before EB14-03
    // was lost on recreation, reopening an empty sheet).
    @Suppress("UNCHECKED_CAST")
    private fun restoreTargets(): List<Any> {
        val args = arguments ?: return emptyList()
        val kinds = args.getIntArray(KEY_KINDS) ?: return emptyList()
        val aisMmsis = args.getIntArray(KEY_AIS_MMSIS) ?: IntArray(0)
        val navtexMessages = args.getSerializable(KEY_NAVTEX_MESSAGES) as? ArrayList<NavtexMessage> ?: arrayListOf()
        val s57Objects = args.getSerializable(KEY_S57_OBJECTS) as? ArrayList<S57Object> ?: arrayListOf()
        val plugin = NauticalPlugin.getInstance()
        var aisIdx = 0
        var navtexIdx = 0
        var s57Idx = 0
        val restored = mutableListOf<Any>()
        for (kind in kinds) {
            when (kind) {
                KIND_AIS -> {
                    if (aisIdx < aisMmsis.size) {
                        // Live re-resolution: a target that has since
                        // disappeared is simply dropped from the reopened list.
                        plugin?.aisManager?.getAisObject(aisMmsis[aisIdx])?.let { restored.add(it) }
                        aisIdx++
                    }
                }
                KIND_NAVTEX -> {
                    if (navtexIdx < navtexMessages.size) restored.add(navtexMessages[navtexIdx++])
                }
                KIND_S57 -> {
                    if (s57Idx < s57Objects.size) restored.add(s57Objects[s57Idx++])
                }
            }
        }
        return restored
    }

    private fun createTargetRow(target: Any): View {
        val context = requireContext()
        val plugin = NauticalPlugin.getInstance()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dpToPx(context, 48f)
            setPadding(0, dpToPx(context, 10f), 0, dpToPx(context, 10f))
            setBackgroundResource(net.osmand.plus.utils.AndroidUtils.resolveAttribute(context, android.R.attr.selectableItemBackground))
            isClickable = true
            setOnClickListener {
                dismiss()
                val mapActivity = activity as? net.osmand.plus.activities.MapActivity ?: return@setOnClickListener
                val arbitrator = NauticalTouchArbitrator(mapActivity)
                arbitrator.showTargetDetails(target)
            }
        }

        if (target is AisObject) {
            val resolvedAis = plugin?.aisManager?.getAisObject(target.mmsi) ?: target
            val themedCtx = androidx.appcompat.view.ContextThemeWrapper(context, R.style.OsmandLightTheme)
            val iconView = ImageView(themedCtx).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(context, 36f), dpToPx(context, 36f)).apply {
                    marginEnd = dpToPx(context, 12f)
                }
                val iconRes = selectBitmap(resolvedAis.objectClass)
                val iconColor = selectColor(resolvedAis.objectClass)
                val drawable = ContextCompat.getDrawable(themedCtx, iconRes)?.mutate()
                if (iconColor != 0) {
                    drawable?.colorFilter = PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
                }
                setImageDrawable(drawable)
                contentDescription = themedCtx.getString(R.string.nautical_ais_target_icon_desc)
            }
            row.addView(iconView)

            val textLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val shipName = resolvedAis.shipName?.trim()
            val titleView = TextView(context).apply {
                text = if (!shipName.isNullOrEmpty()) shipName else getString(R.string.nautical_mmsi_fmt, resolvedAis.mmsi.toString())
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            textLayout.addView(titleView)

            val subtitleSb = StringBuilder()
            val shipType = resolvedAis.getShipTypeString()
            if (shipType.isNotEmpty()) subtitleSb.append(shipType)
            val status = resolvedAis.getNavStatusString()
            if (status.isNotEmpty()) {
                if (subtitleSb.isNotEmpty()) subtitleSb.append(" • ")
                subtitleSb.append(status)
            }
            val subtitleView = TextView(context).apply {
                text = subtitleSb.toString()
                textSize = 12f
                setTextColor(ColorUtilities.getSecondaryTextColor(requireActivity().application as OsmandApplication, false))
            }
            textLayout.addView(subtitleView)
            row.addView(textLayout)

            // Right side metrics (Range, SOG, CPA)
            val rightLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            val ownLoc = plugin?.application?.locationProvider?.lastKnownLocation
            val pos = target.position
            if (ownLoc != null && pos != null) {
                val targetLoc = net.osmand.Location("AIS").apply {
                    latitude = pos.latitude
                    longitude = pos.longitude
                }
                val distNm = ownLoc.distanceTo(targetLoc) / 1852.0
                val bearingDeg = (ownLoc.bearingTo(targetLoc) + 360f) % 360f
                val distView = TextView(context).apply {
                    text = getString(R.string.nautical_ais_range_bearing, context.getString(R.string.nautical_fmt_nm1, distNm), String.format(Locale.US, "%03.0f°", bearingDeg))
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                rightLayout.addView(distView)
            }

            if (target.sog != AisObjectConstants.INVALID_SOG && target.sog > 0) {
                val sogView = TextView(context).apply {
                    text = context.getString(R.string.nautical_fmt_kn, target.sog)
                    textSize = 12f
                    setTextColor(ColorUtilities.getSecondaryTextColor(requireActivity().application as OsmandApplication, false))
                }
                rightLayout.addView(sogView)
            }

            if (target.cpa.valid) {
                val isDanger = checkDanger(target, plugin)
                val cpaView = TextView(context).apply {
                    text = getString(R.string.nautical_cockpit_vhf_threat, String.format(Locale.US, "%.1f", target.cpa.cpa))
                    textSize = 11f
                    if (isDanger) {
                        setTextColor(ContextCompat.getColor(requireContext(), R.color.nautical_ais_danger_icon))
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    } else {
                        setTextColor(ColorUtilities.getSecondaryTextColor(requireActivity().application as OsmandApplication, false))
                    }
                }
                rightLayout.addView(cpaView)
            }

            row.addView(rightLayout)
        } else {
            val textView = TextView(context).apply {
                val name = when (target) {
                    is NavtexMessage -> getString(R.string.nautical_navtex_target, target.id)
                    is S57Object -> getString(R.string.nautical_s57_target, target.attributes["OBJNAM"] ?: target.acronym)
                    else -> target.toString()
                }
                text = name
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(textView)
        }

        return row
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
            AisObjType.AIS_INVALID -> R.drawable.ic_action_motorboat
            AisObjType.AIS_LANDSTATION -> R.drawable.ic_action_antenna
            AisObjType.AIS_AIRPLANE -> R.drawable.ic_action_aircraft
            AisObjType.AIS_SART -> R.drawable.ic_action_alert
            AisObjType.AIS_ATON -> R.drawable.ic_action_target
            AisObjType.AIS_ATON_VIRTUAL -> R.drawable.ic_action_target
        }
    }

    // AIS type color scheme shared with the map drawable and details dialog.
    private fun selectColor(type: AisObjType): Int {
        val app = requireActivity().application as? OsmandApplication
        if (app != null && NauticalPlugin.isNightVision(app)) {
            return ContextCompat.getColor(requireContext(), R.color.nautical_night_vision_primary)
        }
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

    private fun dpToPx(context: Context, dp: Float): Int {
        return (dp * context.resources.displayMetrics.density).toInt()
    }
}
