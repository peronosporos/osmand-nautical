package net.osmand.plus.plugins.nautical.ui.widgets

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import net.osmand.Location
import net.osmand.data.LatLon
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.base.bottomsheetmenu.BaseBottomSheetItem
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.engine.MarineState
import net.osmand.plus.plugins.nautical.engine.hasValidFix
import net.osmand.shared.extensions.toDegrees
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs

/**
 * Standard IMO / GMDSS Maritime VHF Radio Distress & Urgency Script Generator.
 * Formats MAYDAY and PAN-PAN voice recitations with live GPS coordinates,
 * UTC timestamps, vessel identifiers, nature of distress, and POB.
 * Features 1-tap Clipboard Copy and Text-To-Speech practice recitation.
 */
/**
 * Pure restore/sanitize logic for the distress script selections. The
 * canonical English nature phrases are the exact strings spoken in the
 * GMDSS script; they are used here only to validate a saved selection, the
 * script itself is unchanged.
 */
object VhfScriptSelection {
    val canonicalNatures: Set<String> = setOf(
        "SINKING / FLOODING",
        "FIRE / EXPLOSION",
        "GROUNDING",
        "COLLISION",
        "MAN OVERBOARD",
        "DISABLED / ADRIFT",
        "MEDICAL EMERGENCY"
    )

    const val DEFAULT_NATURE = "SINKING / FLOODING"
    const val DEFAULT_PERSONS_ON_BOARD = 4

    fun sanitize(
        callType: VhfDistressScriptBottomSheet.CallType?,
        nature: String?,
        personsOnBoard: Int
    ): Triple<VhfDistressScriptBottomSheet.CallType, String, Int> {
        val safeCallType = callType ?: VhfDistressScriptBottomSheet.CallType.MAYDAY
        val safeNature = if (nature != null && nature in canonicalNatures) nature else DEFAULT_NATURE
        val safePersons = personsOnBoard.coerceIn(1, 99)
        return Triple(safeCallType, safeNature, safePersons)
    }

    fun callTypeButtonId(callType: VhfDistressScriptBottomSheet.CallType): Int = when (callType) {
        VhfDistressScriptBottomSheet.CallType.MAYDAY -> R.id.btn_type_mayday
        VhfDistressScriptBottomSheet.CallType.PAN_PAN -> R.id.btn_type_pan_pan
        VhfDistressScriptBottomSheet.CallType.SECURITE -> R.id.btn_type_securite
    }

    fun chipIdForNature(nature: String): Int = when (nature) {
        "SINKING / FLOODING" -> R.id.chip_sinking
        "FIRE / EXPLOSION" -> R.id.chip_fire
        "GROUNDING" -> R.id.chip_grounding
        "COLLISION" -> R.id.chip_collision
        "MAN OVERBOARD" -> R.id.chip_mob
        "DISABLED / ADRIFT" -> R.id.chip_adrift
        "MEDICAL EMERGENCY" -> R.id.chip_medical
        // Unknown phrases (e.g. from a future edit) keep the default chip
        // selected instead of leaving the group with nothing checked.
        else -> R.id.chip_sinking
    }

    fun natureForChipId(chipId: Int): String? = when (chipId) {
        R.id.chip_sinking -> "SINKING / FLOODING"
        R.id.chip_fire -> "FIRE / EXPLOSION"
        R.id.chip_grounding -> "GROUNDING"
        R.id.chip_collision -> "COLLISION"
        R.id.chip_mob -> "MAN OVERBOARD"
        R.id.chip_adrift -> "DISABLED / ADRIFT"
        R.id.chip_medical -> "MEDICAL EMERGENCY"
        else -> null
    }
}

class VhfDistressScriptBottomSheet : BaseNauticalBottomSheet() {

    enum class CallType {
        MAYDAY, PAN_PAN, SECURITE
    }

    /**
     * EB4-04: the position a distress call is allowed to claim, with the
     * fix's own timestamp and whether it passed the freshness gate. A fix
     * that failed the gate still carries its coordinates (they are the best
     * information available to the rescuer) but [fresh] is false, so the
     * script labels it LAST KNOWN and stamps it with the fix time instead
     * of presenting it as the current position.
     */
    private data class DistressFix(
        val lat: Double,
        val lon: Double,
        val fixTimeMs: Long?,
        val fresh: Boolean
    )

    private var callType = CallType.MAYDAY
    private var natureOfDistress = "SINKING / FLOODING"
    private var personsOnBoard = 4
    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    private lateinit var scriptTextView: TextView
    private lateinit var txtPobCount: TextView
    private lateinit var btnSpeakScript: MaterialButton
    private lateinit var btnCopyScript: MaterialButton

    private val utcTimeFormat = SimpleDateFormat("HH:mm 'UTC'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The composed distress setup (call type, nature, POB) survives
        // rotations; nothing is more disruptive than losing a half-spoken
        // MAYDAY composition to a screen turn.
        outState.putString(KEY_CALL_TYPE, callType.name)
        outState.putString(KEY_NATURE_OF_DISTRESS, natureOfDistress)
        outState.putInt(KEY_PERSONS_ON_BOARD, personsOnBoard)
    }

    override fun createMenuItems(savedInstanceState: Bundle?) {
        // Restore a previously composed selection before the views are
        // wired, so the toggles and script below reflect it.
        savedInstanceState?.let { saved ->
            val savedCallType = saved.getString(KEY_CALL_TYPE)
                ?.let { name -> CallType.entries.firstOrNull { it.name == name } }
            val restored = VhfScriptSelection.sanitize(
                savedCallType,
                saved.getString(KEY_NATURE_OF_DISTRESS),
                saved.getInt(KEY_PERSONS_ON_BOARD, VhfScriptSelection.DEFAULT_PERSONS_ON_BOARD)
            )
            callType = restored.first
            natureOfDistress = restored.second
            personsOnBoard = restored.third
        }

        val title = when (callType) {
            CallType.MAYDAY -> getString(R.string.nautical_vhf_mayday_script_title)
            CallType.PAN_PAN -> getString(R.string.nautical_vhf_pan_pan_script_title)
            CallType.SECURITE -> getString(R.string.nautical_vhf_securite_script_title)
        }
        addTitleItem(title)

        val themedCtx = net.osmand.plus.utils.UiUtilities.getThemedContext(requireContext(), nightMode)
        val customView = LayoutInflater.from(themedCtx).inflate(R.layout.bottom_sheet_vhf_distress_script, null)

        val toggleCallType = customView.findViewById<MaterialButtonToggleGroup>(R.id.toggle_call_type)
        val chipGroupNature = customView.findViewById<ChipGroup>(R.id.chip_group_distress_nature)
        scriptTextView = customView.findViewById(R.id.txt_distress_script_body)
        txtPobCount = customView.findViewById(R.id.txt_pob_count)
        val btnPobMinus = customView.findViewById<View>(R.id.btn_pob_minus)
        val btnPobPlus = customView.findViewById<View>(R.id.btn_pob_plus)
        btnSpeakScript = customView.findViewById(R.id.btn_speak_distress_script)
        btnCopyScript = customView.findViewById(R.id.btn_copy_distress_script)

        // Initialize TTS
        initTextToSpeech()

        toggleCallType.check(VhfScriptSelection.callTypeButtonId(callType))
        toggleCallType.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                callType = when (checkedId) {
                    R.id.btn_type_mayday -> CallType.MAYDAY
                    R.id.btn_type_pan_pan -> CallType.PAN_PAN
                    R.id.btn_type_securite -> CallType.SECURITE
                    else -> CallType.MAYDAY
                }
                updateScript()
            }
        }

        chipGroupNature.setOnCheckedStateChangeListener { _, checkedIds ->
            if (checkedIds.isNotEmpty()) {
                // Chip labels are localized, but the spoken distress script is
                // canonical English (GMDSS): map the chip id to the phrase.
                natureOfDistress = when (checkedIds[0]) {
                    R.id.chip_sinking -> "SINKING / FLOODING"
                    R.id.chip_fire -> "FIRE / EXPLOSION"
                    R.id.chip_grounding -> "GROUNDING"
                    R.id.chip_collision -> "COLLISION"
                    R.id.chip_mob -> "MAN OVERBOARD"
                    R.id.chip_adrift -> "DISABLED / ADRIFT"
                    R.id.chip_medical -> "MEDICAL EMERGENCY"
                    else -> "SINKING / FLOODING"
                }
                updateScript()
            }
        }
        // Reflect a restored nature selection on the chips (the listener
        // above re-derives the same phrase, keeping field and UI in sync).
        chipGroupNature.check(VhfScriptSelection.chipIdForNature(natureOfDistress))

        btnPobMinus.setOnClickListener {
            if (personsOnBoard > 1) {
                personsOnBoard--
                txtPobCount.text = personsOnBoard.toString()
                updateScript()
            }
        }

        btnPobPlus.setOnClickListener {
            if (personsOnBoard < 99) {
                personsOnBoard++
                txtPobCount.text = personsOnBoard.toString()
                updateScript()
            }
        }

        btnCopyScript.setOnClickListener {
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText("VHF Distress Script", scriptTextView.text)
            clipboard?.setPrimaryClip(clip)
            val app = activity?.application as? OsmandApplication
            app?.showToastMessage(R.string.copied_to_clipboard)
        }

        btnSpeakScript.setOnClickListener {
            speakCurrentScript()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            NauticalPlugin.engine?.marineStateFlow?.collectLatest {
                updateScript()
            }
        }

        txtPobCount.text = personsOnBoard.toString()

        val app = activity?.application as? OsmandApplication
        val isNightVision = app?.let { NauticalPlugin.isNightVision(it) } ?: false
        if (isNightVision) {
            customView.setBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_bg))
            customView.findViewById<View>(R.id.drag_handle)?.setBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_muted))
            customView.findViewById<TextView>(R.id.txt_nature_label)?.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            customView.findViewById<TextView>(R.id.txt_pob_label)?.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_data))
            txtPobCount.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            customView.findViewById<com.google.android.material.card.MaterialCardView>(R.id.card_distress_script)?.apply {
                setCardBackgroundColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_bg))
                strokeColor = ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary)
            }
            scriptTextView.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            btnCopyScript.setTextColor(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            btnCopyScript.strokeColor = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.nautical_night_vision_primary))
            btnSpeakScript.backgroundTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.nautical_status_text_emergency))
        }

        updateScript()

        items.add(BaseBottomSheetItem.Builder().setCustomView(customView).create())
    }

    private fun initTextToSpeech() {
        tts = TextToSpeech(requireContext().applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                isTtsReady = true
            }
        }
    }

    private fun speakCurrentScript() {
        if (!isTtsReady || tts == null) {
            initTextToSpeech()
            return
        }
        val text = scriptTextView.text.toString()
            .replace("/", ", ")
            .replace("•", ", ")
            // Only the trailing procedure word: a blanket replace also
            // corrupted "MAN OVERBOARD" into "MAN Over.BOARD".
            .replace(Regex("OVER$"), "Over.")
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "vhf_distress_tts")
    }

    private fun toNatoPhonetic(text: String): String {
        val natoMap = mapOf(
            'A' to "Alpha", 'B' to "Bravo", 'C' to "Charlie", 'D' to "Delta", 'E' to "Echo",
            'F' to "Foxtrot", 'G' to "Golf", 'H' to "Hotel", 'I' to "India", 'J' to "Juliett",
            'K' to "Kilo", 'L' to "Lima", 'M' to "Mike", 'N' to "November", 'O' to "Oscar",
            'P' to "Papa", 'Q' to "Quebec", 'R' to "Romeo", 'S' to "Sierra", 'T' to "Tango",
            'U' to "Uniform", 'V' to "Victor", 'W' to "Whiskey", 'X' to "X-ray", 'Y' to "Yankee",
            'Z' to "Zulu", '0' to "Zero", '1' to "One", '2' to "Two", '3' to "Three",
            '4' to "Four", '5' to "Five", '6' to "Six", '7' to "Seven", '8' to "Eight", '9' to "Nine"
        )
        return text.uppercase(Locale.US)
            .filter { it.isLetterOrDigit() }
            .map { char -> natoMap[char] ?: char.toString() }
            .joinToString(" ")
    }

    private fun getNearestLandmarkReference(lat: Double, lon: Double): String? {
        val app = activity?.application as? OsmandApplication ?: return null
        val dbHelper = net.osmand.plus.plugins.nautical.s57.S57SqliteHelper(app)
        val degRadius = 0.2 // ~12 NM
        val features = try {
            dbHelper.queryFeatures(lat - degRadius, lat + degRadius, lon - degRadius, lon + degRadius, listOf("LNDARE", "ISLAND", "SEAMRK", "LIGHTS", "BCNCAR"), limit = 30)
        } catch (e: Exception) {
            emptyList()
        } finally {
            // S57SqliteHelper is a plain SQLiteOpenHelper (no singleton), so
            // close it after the query; queryFeatures materializes its result
            // list and keeps no live cursor. Same pattern as the channel picker.
            dbHelper.close()
        }

        var nearestDist = Double.MAX_VALUE
        var nearestName: String? = null
        var nearestBearing = 0.0

        for (f in features) {
            val name = f.attributes["OBJNAM"] ?: f.attributes["NOBJNM"] ?: f.attributes["name"]
            if (!name.isNullOrBlank()) {
                val p = when (val g = f.geometries.firstOrNull()) {
                    is net.osmand.plus.plugins.nautical.s57.S57Geometry.Point -> g.position
                    is net.osmand.plus.plugins.nautical.s57.S57Geometry.Line -> g.nodes.firstOrNull()
                    is net.osmand.plus.plugins.nautical.s57.S57Geometry.Area -> g.boundaries.firstOrNull()?.firstOrNull()
                    else -> null
                } ?: continue

                val distM = net.osmand.util.MapUtils.getDistance(lat, lon, p.latitude, p.longitude)
                if (distM < nearestDist) {
                    nearestDist = distM
                    nearestName = name
                    nearestBearing = (net.osmand.shared.util.KMapUtils.getBearing(p.latitude, p.longitude, lat, lon).toDegrees() + 360.0) % 360.0
                }
            }
        }

        return if (nearestName != null && nearestDist < 50000.0) {
            val distNm = nearestDist / 1852.0
            String.format(Locale.US, "BEARING %.0f° TRUE, %.1f NM FROM %s", nearestBearing, distNm, nearestName.uppercase(Locale.US))
        } else {
            null
        }
    }

    /**
     * EB4-04: position resolution with a staleness gate. The freshness
     * boundary is MarineState.hasValidFix's 30 s honest-fix gate (the
     * in-repo authority): a fresh Signal K fix wins; a frozen feed no longer
     * outranks a fresher GPS fix; and a fix that is stale on every available
     * source is still handed to the rescuer, labeled as last known.
     */
    private fun resolveDistressFix(state: MarineState?, loc: Location?): DistressFix {
        val nowMs = System.currentTimeMillis()
        val skLat = state?.latitude
        val skLon = state?.longitude
        val skTime = state?.timestamps?.get("navigation.position")
        val gpsTime = loc?.time?.takeIf { it > 0 }

        return when {
            skLat != null && skLon != null && state?.hasValidFix == true ->
                DistressFix(skLat, skLon, skTime, true)
            loc != null && gpsTime != null && nowMs - gpsTime < FRESH_FIX_MAX_AGE_MS ->
                DistressFix(loc.latitude, loc.longitude, gpsTime, true)
            // Neither source is fresh: hand over the newer of the two fixes,
            // labeled as last known.
            skLat != null && skLon != null && (gpsTime == null || (skTime ?: 0L) >= gpsTime) ->
                DistressFix(skLat, skLon, skTime, false)
            loc != null ->
                DistressFix(loc.latitude, loc.longitude, gpsTime, false)
            else ->
                DistressFix(0.0, 0.0, null, false)
        }
    }

    private fun updateScript() {
        val app = activity?.application as? OsmandApplication
        val settings = app?.settings
        val state = NauticalPlugin.engine?.getCurrentState()
        val loc = app?.locationProvider?.lastKnownLocation

        val vesselName = state?.vesselName?.takeIf { it.isNotEmpty() } ?: "MY VESSEL"
        val callsign = (state?.vesselCallsign ?: state?.vesselCallSign)?.takeIf { it.isNotEmpty() } ?: "CALLSIGN"
        val ownMmsi = state?.vesselMmsi ?: settings?.NAUTICAL_AIS_OWN_MMSI?.get() ?: 0
        val mmsiStr = if (ownMmsi > 0) ownMmsi.toString() else "MMSI"

        val fix = resolveDistressFix(state, loc)
        val lat = fix.lat
        val lon = fix.lon
        val formattedPos = formatPositionDdm(lat, lon)
        val timeUtc = utcTimeFormat.format(Date())
        val landmarkRef = if (lat != 0.0 && lon != 0.0) getNearestLandmarkReference(lat, lon) else null

        // EB4-04 stale-fix labeling: the no-fix wording is unchanged; a fix
        // that passed the freshness gate reads as the current position; a
        // stale fix says LAST KNOWN and carries its own fix time.
        val noFix = lat == 0.0 && lon == 0.0
        val posLeadDistress = if (noFix || fix.fresh) "MY POSITION IS:\n" else "MY LAST KNOWN POSITION IS:\n"
        val posLeadSafety = if (noFix || fix.fresh) "POSITION: " else "LAST KNOWN POSITION: "
        val fixStamp = if (noFix || fix.fresh) {
            "AT $timeUtc"
        } else {
            val fixUtc = fix.fixTimeMs?.let { utcTimeFormat.format(Date(it)) } ?: "TIME UNKNOWN"
            "FIXED AT $fixUtc"
        }

        val sb = StringBuilder()

        val upperVesselName = vesselName.uppercase(Locale.US)
        val upperCallsign = callsign.uppercase(Locale.US)
        val phoneticName = toNatoPhonetic(upperVesselName)
        val phoneticCallsign = if (upperCallsign != "CALLSIGN") toNatoPhonetic(upperCallsign) else ""

        when (callType) {
            CallType.MAYDAY -> {
                sb.append("MAYDAY, MAYDAY, MAYDAY\n")
                sb.append("THIS IS ").append(upperVesselName).append(", ")
                    .append(upperVesselName).append(", ")
                    .append(upperVesselName).append("\n")
                if (phoneticName.isNotEmpty()) {
                    sb.append("PHONETIC: ").append(phoneticName).append("\n")
                }
                sb.append("CALLSIGN: ").append(upperCallsign)
                if (phoneticCallsign.isNotEmpty()) {
                    sb.append(" [").append(phoneticCallsign).append("]")
                }
                sb.append("\nMMSI: ").append(mmsiStr).append("\n\n")

                sb.append("MAYDAY ").append(upperVesselName).append("\n")
                sb.append(posLeadDistress).append(formattedPos).append("\n").append(fixStamp)
                if (landmarkRef != null) {
                    sb.append("\n(").append(landmarkRef).append(")")
                }
                sb.append("\n\nNATURE OF DISTRESS: ").append(natureOfDistress).append("\n")
                sb.append("REQUIRE IMMEDIATE ASSISTANCE\n")
                sb.append(personsOnBoard).append(" PERSONS ON BOARD\n")
                sb.append("OVER")
            }
            CallType.PAN_PAN -> {
                sb.append("PAN-PAN, PAN-PAN, PAN-PAN\n")
                sb.append("ALL STATIONS, ALL STATIONS, ALL STATIONS\n")
                sb.append("THIS IS ").append(upperVesselName).append(", ")
                    .append(upperVesselName).append(", ")
                    .append(upperVesselName).append("\n")
                if (phoneticName.isNotEmpty()) {
                    sb.append("PHONETIC: ").append(phoneticName).append("\n")
                }
                sb.append("CALLSIGN: ").append(upperCallsign)
                if (phoneticCallsign.isNotEmpty()) {
                    sb.append(" [").append(phoneticCallsign).append("]")
                }
                sb.append("\nMMSI: ").append(mmsiStr).append("\n\n")

                sb.append(posLeadDistress).append(formattedPos).append("\n").append(fixStamp)
                if (landmarkRef != null) {
                    sb.append("\n(").append(landmarkRef).append(")")
                }
                sb.append("\n\nURGENT SITUATION: ").append(natureOfDistress).append("\n")
                sb.append("REQUIRE ASSISTANCE / MONITORING\n")
                sb.append(personsOnBoard).append(" PERSONS ON BOARD\n")
                sb.append("OVER")
            }
            CallType.SECURITE -> {
                sb.append("SECURITE, SECURITE, SECURITE\n")
                sb.append("ALL STATIONS, ALL STATIONS, ALL STATIONS\n")
                sb.append("THIS IS ").append(upperVesselName).append(", ")
                    .append(upperVesselName).append(", ")
                    .append(upperVesselName).append("\n")
                if (phoneticName.isNotEmpty()) {
                    sb.append("PHONETIC: ").append(phoneticName).append("\n")
                }
                sb.append("CALLSIGN: ").append(upperCallsign).append(" • MMSI: ").append(mmsiStr).append("\n\n")

                sb.append("NAVIGATIONAL / SAFETY HAZARD REPORT:\n")
                sb.append(posLeadSafety).append(formattedPos).append(" ").append(fixStamp)
                if (landmarkRef != null) {
                    sb.append("\n(").append(landmarkRef).append(")")
                }
                sb.append("\n\nHAZARD / OBSERVATION: ").append(natureOfDistress).append("\n")
                sb.append("ALL VESSELS IN VICINITY PLEASE KEEP SHARP LOOKOUT\n")
                sb.append("OVER")
            }
        }

        scriptTextView.text = sb.toString()
    }

    private fun formatPositionDdm(lat: Double, lon: Double): String {
        if (lat == 0.0 && lon == 0.0) return "UNKNOWN POSITION (NO GPS FIX)"

        val latHem = if (lat >= 0) "N" else "S"
        val absLat = abs(lat)
        val latDeg = absLat.toInt()
        val latMin = (absLat - latDeg) * 60.0

        val lonHem = if (lon >= 0) "E" else "W"
        val absLon = abs(lon)
        val lonDeg = absLon.toInt()
        val lonMin = (absLon - lonDeg) * 60.0

        return String.format(Locale.US, "%02d° %06.3f' %s, %03d° %06.3f' %s", latDeg, latMin, latHem, lonDeg, lonMin, lonHem)
    }

    override fun onDestroyView() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        isTtsReady = false
        super.onDestroyView()
    }

    companion object {
        const val TAG = "VhfDistressScriptBottomSheet"
        private const val KEY_CALL_TYPE = "vhf_call_type"
        private const val KEY_NATURE_OF_DISTRESS = "vhf_nature_of_distress"
        private const val KEY_PERSONS_ON_BOARD = "vhf_persons_on_board"

        // EB4-04: freshness boundary for the distress position, the same 30 s
        // honest-fix boundary as MarineState.hasValidFix (the in-repo
        // authority). GPS fixes use the same boundary for source preference.
        private const val FRESH_FIX_MAX_AGE_MS = 30_000L

        fun show(fragmentManager: FragmentManager) {
            if (fragmentManager.isStateSaved) return
            if (fragmentManager.findFragmentByTag(TAG) == null) {
                VhfDistressScriptBottomSheet().show(fragmentManager, TAG)
            }
        }
    }
}
